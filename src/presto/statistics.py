from collections import Counter, defaultdict
from ipaddress import ip_address
from statistics import mean, median, pstdev, quantiles


def distribution(values: list[float]) -> dict:
    if not values:
        return {"count": 0, "mean": None, "median": None, "p10": None, "cv": None}
    average = mean(values)
    return {"count": len(values), "mean": average, "median": median(values),
            "p10": quantiles(values, n=10, method="inclusive")[0] if len(values) > 1 else None,
            "cv": pstdev(values) / average if len(values) > 1 and average > 0 else None}


def lookup_profile(lookup: dict) -> str:
    details = lookup["profile"]
    return f"{details['resolver']}/{details['transport']}/{ip_address(details['address']).version}"


def dns_diagnostics(lookups: list[dict]) -> dict:
    resolved = [lookup for lookup in lookups if lookup["status"] == "resolved"]
    tested = sum(lookup["status"] != "budget_limited" for lookup in lookups)
    counts, issues, fallback = Counter(), Counter(), Counter()
    for lookup in lookups:
        for attempt in lookup["attempts"]:
            counts[attempt["status"]] += 1
            issues.update(attempt["issues"])
            if lookup["profile"]["transport"] == "udp" and attempt["transport"] == "tcp":
                fallback[attempt["status"]] += 1
    return {"lookups": len(lookups), "tested_lookups": tested, "resolved_lookups": len(resolved),
            "resolution_rate": len(resolved) / tested if tested else None,
            "lookup_outcomes": dict(Counter(lookup["status"] for lookup in lookups)),
            "attempt_outcomes": dict(counts), "issues": dict(issues), "tcp_fallback_outcomes": dict(fallback),
            "latency_ms": distribution([lookup["elapsed_ms"] for lookup in resolved])}


def _delivery(sample: dict) -> list[float | None]:
    return [part["download_to_duration"] if sample["usable"] and part["complete_segment"] else None
            for part in sample["segments"]]


def _on_time(ratio: float | None) -> bool:
    return ratio is not None and ratio <= 1.0


def _mean_or_none(values: list[float]) -> float | None:
    return mean(values) if values else None


def _order(row: dict, quick: bool) -> tuple:
    success = row["success_rate"] or 0
    if quick:
        values = row["end_to_end_mbps"]
        centre = values["median"] or 0
        return (success, values["p10"] if values["p10"] is not None else centre, centre,
                -values["cv"] if values["cv"] is not None else float("-inf"))
    ratio = row["round_median_delivery_ratio"]["median"]
    return (row["real_time_delivery_success_rate"] or 0, success,
            -ratio if ratio is not None else float("-inf"))


def _node_results(observed: dict, eligible_rounds: Counter, quick: bool) -> tuple[list[dict], list[dict]]:
    rows = []
    for (host, address), rounds in observed.items():
        samples = [sample for group in rounds.values() for sample in group]
        successful = [sample for sample in samples if sample["usable"]]
        ratios = [ratio for sample in samples for ratio in _delivery(sample)]
        rates = []
        for group in rounds.values():
            slots = [ratio for sample in group for ratio in _delivery(sample)]
            rates.append(sum(map(_on_time, slots)) / len(slots) if slots else 0.0)
        rows.append({"hostname": host, "address": address, "observed_rounds": len(rounds),
                     "eligible_rounds": eligible_rounds[host], "attempted": len(samples),
                     "completed": len(successful), "transfer_success_rate": len(successful) / len(samples),
                     "real_time_delivery_success_rate": None if quick else mean(rates),
                     "download_to_duration": distribution([r for r in ratios if r is not None]),
                     "end_to_end_mbps": distribution([s["end_to_end_mbps"] for s in successful
                                                        if s["end_to_end_mbps"] is not None])})

    def order(node: dict) -> tuple:
        ratio = node["download_to_duration"]["median"]
        return (node["real_time_delivery_success_rate"] or 0, node["transfer_success_rate"],
                -ratio if ratio is not None else float("-inf"), node["observed_rounds"],
                node["end_to_end_mbps"]["median"] or 0)

    best = {}
    for row in sorted(rows, key=order, reverse=True):
        if row["completed"]:
            best.setdefault(row["hostname"], row)
    return rows, list(best.values())


def _resolver_row(rounds: list[dict], profile: str, family: int, quick: bool) -> dict:
    record_type = "A" if family == 4 else "AAAA"
    dns = dns_diagnostics([lookup for round_ in rounds for lookup in round_["dns"]
                           if lookup["record_type"] == record_type and lookup_profile(lookup) == profile])
    comparable = [round_ for round_ in rounds if family in round_["comparable_families"]]
    observations, good, success_rates, on_time_rates = [], [], [], []
    ratios, round_medians = [], []
    success_rounds = 0
    eligible_rounds = Counter()
    nodes = defaultdict(lambda: defaultdict(list))
    for round_number, round_ in enumerate(comparable):
        by_host = defaultdict(list)
        for sample in round_["samples"]:
            if sample["family"] == family and profile in sample["profiles"]:
                by_host[sample["hostname"]].append(sample)
                nodes[sample["hostname"], sample["address"]][round_number].append(sample)
        selected = round_.get("selected_segments_by_profile", {}).get(profile, round_["selected_segments"])
        hostnames = {segment["hostname"] for segment in selected}
        round_good, round_ratios, host_success, host_on_time = [], [], [], []
        for host in hostnames:
            eligible_rounds[host] += 1
            subset = by_host[host]
            hits = [sample for sample in subset if sample["usable"]]
            delivery = [ratio for sample in subset for ratio in _delivery(sample)]
            observations.extend(subset)
            round_good.extend(hits)
            round_ratios.extend(delivery)
            host_success.append(len(hits) / len(subset) if subset else 0.0)
            host_on_time.append(sum(map(_on_time, delivery)) / len(delivery) if delivery else 0.0)
        if hostnames:
            success_rates.append(mean(host_success))
            on_time_rates.append(mean(host_on_time))
        completed_ratios = [ratio for ratio in round_ratios if ratio is not None]
        if completed_ratios:
            round_medians.append(median(completed_ratios))
        ratios.extend(round_ratios)
        good.extend(round_good)
        success_rounds += bool(completed_ratios if not quick else round_good)
    completed = [ratio for ratio in ratios if ratio is not None]
    on_time = sum(map(_on_time, ratios))
    cdn_nodes, best_nodes = _node_results(nodes, eligible_rounds, quick)
    return {"profile": profile, "rank": None, "comparison_rounds": len(comparable),
            "successful_rounds": success_rounds, "attempted": len(observations), "completed": len(good),
            "success_rate": _mean_or_none(success_rates),
            "transfer_success_rate": len(good) / len(observations) if observations else None,
            "real_time_delivery_success_rate": None if quick else _mean_or_none(on_time_rates),
            "attempted_real_time_delivery_success_rate": on_time / len(ratios) if not quick and ratios else None,
            "on_time_segments": None if quick else on_time,
            "attempted_segment_slots": None if quick else len(ratios),
            "complete_segments": None if quick else len(completed),
            "end_to_end_mbps": distribution([s["end_to_end_mbps"] for s in good if s["end_to_end_mbps"] is not None]),
            "payload_mbps": distribution([s["payload_mbps"] for s in good if s["payload_mbps"] is not None]),
            "download_to_duration": distribution(completed), "round_median_delivery_ratio": distribution(round_medians),
            "dns_ms": dns["latency_ms"], "dns_diagnostics": dns, "cdn_nodes": cdn_nodes,
            "best_observed_nodes": best_nodes, "provisional": quick or len(good) < 5 or success_rounds < 2}


def rankings(rounds: list[dict], profile_ids: list[str], families: tuple[int, ...], quick: bool) -> dict:
    result = {}
    for family in families:
        rows = [_resolver_row(rounds, profile, family, quick) for profile in profile_ids]
        rows.sort(key=lambda row: _order(row, quick), reverse=True)
        previous, rank = None, 0
        for index, row in enumerate(rows, 1):
            if not (row["completed"] if quick else row["complete_segments"]):
                continue
            key = _order(row, quick)
            if key != previous:
                rank = index
            row["rank"] = rank
            previous = key
        result[str(family)] = rows
    return result
