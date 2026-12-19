import json
from pathlib import Path

import pytest

from presto import benchmark
from presto.cli import _configuration, parser
from presto.dns import Attempt, Lookup, Profile
from presto.model import BudgetExhausted, PrestoError
from presto.statistics import dns_diagnostics, rankings
from presto.windows import Environment, Interface

HOST = benchmark.SCREEN_HOST
FIRST = "chongqing/udp/4"
SECOND = "hinet/udp/4"


def sample(profile, ratio, *, address="17.253.117.135", status="complete", speed=30):
    completed = status == "complete"
    part = {"sequence": 1, "duration_s": 4, "complete_segment": completed,
            "download_to_duration": ratio if completed else None}
    return {"hostname": HOST, "address": address, "family": 4, "profiles": [profile],
            "usable": completed, "status": status, "segments": [part],
            "end_to_end_mbps": speed, "payload_mbps": speed + 1}


def trial(*samples, comparable=True, dns=()):
    return {"dns": list(dns), "samples": list(samples), "selected_segments": [{"hostname": HOST}],
            "comparable_families": [4] if comparable else []}


def test_realtime_deadline_takes_priority_over_http_completion():
    rows = rankings([trial(sample(FIRST, 1.25), sample(SECOND, 1.0)),
                     trial(sample(FIRST, 1.50), sample(SECOND, None, status="timeout"))],
                    [FIRST, SECOND], (4,), False)["4"]
    ready, slow = rows
    assert (ready["profile"], ready["rank"], slow["rank"]) == (SECOND, 1, 2)
    assert ready["real_time_delivery_success_rate"] == 0.5 and ready["success_rate"] == 0.5
    assert slow["real_time_delivery_success_rate"] == 0.0 and slow["success_rate"] == 1.0
    assert ready["attempted_segment_slots"] == 2 and ready["on_time_segments"] == 1


@pytest.mark.parametrize("status", ["timeout", "incomplete", "network_error", "payload_limit"])
def test_failed_or_partial_transfer_stays_in_denominator(status):
    [row] = rankings([trial(sample(FIRST, 0.5), sample(FIRST, None, status=status, speed=1000))],
                     [FIRST], (4,), False)["4"]
    assert row["real_time_delivery_success_rate"] == 0.5
    assert row["transfer_success_rate"] == 0.5
    assert row["end_to_end_mbps"]["median"] == 30 and row["end_to_end_mbps"]["p10"] is None
    assert row["provisional"]


def test_equal_round_weight_and_missing_dns_do_not_promote_single_fast_node():
    samples = [sample(FIRST, 0.25, address=f"17.253.117.{index}") for index in range(1, 6)]
    [row] = rankings([trial(*samples), trial(), trial(sample(FIRST, None, status="skipped_budget"), comparable=False)],
                     [FIRST], (4,), False)["4"]
    assert row["comparison_rounds"] == 2
    assert row["real_time_delivery_success_rate"] == 0.5 and row["on_time_segments"] == 5
    assert row["attempted_real_time_delivery_success_rate"] == 1.0
    [best] = row["best_observed_nodes"]
    assert best["real_time_delivery_success_rate"] == 1 and best["observed_rounds"] == 1
    assert best["eligible_rounds"] == 2
    assert row["provisional"]


def test_normalised_tie_break_weights_rounds_and_ignores_mbps():
    first = trial(*[sample(FIRST, 0.1, speed=800, address=f"17.253.117.{index}") for index in range(1, 6)],
                  sample(SECOND, 0.4, speed=20))
    second = trial(sample(FIRST, 0.9, speed=800), sample(SECOND, 0.4, speed=20))
    better, worse = rankings([first, second], [FIRST, SECOND], (4,), False)["4"]
    assert better["profile"] == SECOND and worse["profile"] == FIRST
    assert worse["download_to_duration"]["median"] == 0.1
    assert worse["round_median_delivery_ratio"]["median"] == 0.5
    assert not worse["provisional"]


def test_quick_leaves_realtime_unknown_even_when_range_covers_whole_segment():
    [row] = rankings([trial(sample(FIRST, 0.3))], [FIRST], (4,), True)["4"]
    assert row["rank"] == 1 and row["real_time_delivery_success_rate"] is None
    assert row["on_time_segments"] is None and row["provisional"]


def test_shared_resolver_statistics_match_android_contract():
    fixture = Path(__file__).parent / "fixtures/v020-contract.json"
    vector = json.loads(fixture.read_text(encoding="utf-8"))["resolver_statistics"]
    profiles, hosts, duration = (vector[key] for key in ("profiles", "hostnames", "duration_s"))
    rounds = []
    for case in vector["rounds"]:
        samples = []
        for job in case["jobs"]:
            completed = job["status"] == "complete"
            samples.append({
                "profiles": [profiles[index] for index in job["profiles"]], "hostname": hosts[job["host"]],
                "address": f"17.253.117.{job['peer']}", "family": 4, "status": job["status"], "usable": completed,
                "end_to_end_mbps": job["bytes"] * 8 / (job["seconds"] * 1_000_000), "payload_mbps": None,
                "segments": [{"complete_segment": completed,
                              "download_to_duration": job["seconds"] / duration if completed else None}],
            })
        dns = []
        for index in case.get("no_dns_answer", ()):
            resolver = profiles[index].split("/")[0]
            profile = {"resolver": resolver, "transport": "udp", "address": "8.8.8.8"}
            dns.append({"name": hosts[0], "profile": profile, "record_type": "A", "status": "no_data",
                        "attempts": [{"transport": "udp", "status": "no_data", "issues": []}]})
        round_ = trial(*samples, comparable=case["status"] in {"finished", "no_eligible_endpoints"}, dns=dns)
        round_["selected_segments"] = [{"hostname": hosts[index]} for index in case["hosts"]]
        rounds.append(round_)
    rows = rankings(rounds, profiles, (4,), False)["4"]
    expected = vector["expected"]
    for key, field in (("profiles", "profile"), ("ranks", "rank"), ("on_time_rates", "real_time_delivery_success_rate"),
                       ("http_rates", "success_rate"), ("provisional", "provisional"),
                       ("on_time_segments", "on_time_segments"), ("complete_segments", "complete_segments"),
                       ("attempted_segment_slots", "attempted_segment_slots")):
        assert [row[field] for row in rows] == expected[key]
    assert [row["round_median_delivery_ratio"]["median"] for row in rows] == expected["round_median_ratios"]
    assert all(row["comparison_rounds"] == expected["comparison_rounds"] for row in rows)
    chongqing = rows[2]
    assert chongqing["dns_diagnostics"]["lookup_outcomes"] == {"no_data": 2}
    assert chongqing["transfer_success_rate"] == chongqing["attempted_real_time_delivery_success_rate"] == 6 / 7
    assert len(chongqing["cdn_nodes"]) == 6
    [best] = chongqing["best_observed_nodes"]
    assert (best["address"], best["observed_rounds"], best["eligible_rounds"]) == ("17.253.117.2", 1, 4)


def test_dns_diagnostics_keep_failed_fallback_and_capped_outcomes():
    profile = {"resolver": "chongqing", "transport": "udp", "address": "61.128.128.68"}
    base = {"profile": profile, "name": HOST, "record_type": "A"}
    udp = {"transport": "udp", "status": "timeout", "issues": []}
    resolved = base | {"status": "resolved", "elapsed_ms": 2030,
                       "attempts": [udp, {"transport": "tcp", "status": "answered", "issues": []}]}
    timeout = base | {"status": "timeout", "elapsed_ms": 4000,
                      "attempts": [udp, {"transport": "tcp", "status": "timeout", "issues": []}]}
    capped = base | {"status": "budget_limited", "elapsed_ms": 2000,
                     "attempts": [udp, {"transport": "tcp", "status": "budget_limited", "issues": []}]}
    report = dns_diagnostics([resolved, timeout, capped])
    assert report["resolution_rate"] == 0.5 and report["latency_ms"]["median"] == 2030
    assert report["tcp_fallback_outcomes"] == {"answered": 1, "timeout": 1, "budget_limited": 1}
    [row] = rankings([trial(comparable=False, dns=(resolved, timeout, capped))], [FIRST], (4,), False)["4"]
    assert row["rank"] is None and row["real_time_delivery_success_rate"] is None
    assert row["dns_diagnostics"] == report


def test_capped_screen_records_every_outcome_and_uses_no_media(monkeypatch):
    class Resolver:
        def __init__(self, http, *_):
            self.budget = http.budget

        def lookup(self, name, record_type, profile, interface, **_):
            try:
                self.budget.begin("dns_udp")
            except BudgetExhausted:
                return Lookup(profile, name, record_type, "budget_limited")
            return Lookup(profile, name, record_type, "resolved", ["17.253.117.135"],
                          [Attempt("udp", name, record_type, status="answered")])

    monkeypatch.setattr(benchmark, "Dns", Resolver)
    settings = benchmark.Settings("quick", 1, 0, 1024, 2, 1, 1, 1024, None, 0, (4, 6), 42, True)
    interface = Interface(25, "WLAN", "Wi-Fi", ("10.0.0.2",), {4: 20})
    environment = Environment([interface], [], False, False)
    candidates = [Profile("chongqing", "udp", "61.128.128.68"), Profile("hinet", "udp", "168.95.1.1")]
    report = benchmark.run(settings, environment, None, candidates, None)
    [round_] = report["rounds"]
    assert len(round_["dns"]) == 4 and len(round_["samples"]) == 0
    assert [lookup["status"] for lookup in round_["dns"]].count("budget_limited") == 3
    assert report["budget"]["requests"] == {"dns_udp": 2}
    assert report["rankings"] == {}
    assert len(report["screening"]["shortlist"]["4"]) == 1


def test_imports_family_and_transport_from_validated_catalogue(tmp_path):
    path = tmp_path / "screen.json"
    path.write_text(json.dumps({"schema_version": 2, "screening": {"hostname": HOST,
                                "shortlist": {"4": [FIRST, "google/doh/4"], "6": [SECOND]}}}))
    args = parser().parse_args(["benchmark", "--mode", "standard", "--family", "ipv4", "--from-screen", str(path),
                                "--resolver", "google", "--no-export"])
    _, candidates, *_ = _configuration(args)
    assert [profile.id for profile in candidates] == ["google/doh/4"]
    assert candidates[0].address == "8.8.8.8"
    args.resolver = ["hinet"]
    with pytest.raises(PrestoError, match="No eligible screening profile"):
        _configuration(args)
