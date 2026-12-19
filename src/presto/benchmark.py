import random
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from ipaddress import ip_address
from pathlib import Path
from secrets import randbits
from typing import Callable

from presto import __version__
from presto.attribution import NetworkLookup, identify
from presto.dns import Dns, Profile, answer_changes
from presto.hls import Discovery, Segment
from presto.http import Https, Transfer
from presto.measurement import MIB as MIB
from presto.measurement import RECORD_FAMILIES, SCREEN_HOST, MeasurementPlan, candidate_order
from presto.model import Budget, BudgetExhausted, ByteRange, PrestoError, https_url
from presto.statistics import lookup_profile, rankings
from presto.windows import Environment, RouteEvidence


@dataclass(frozen=True)
class Settings:
    mode: str
    rounds: int
    segments: int
    max_bytes: int
    max_requests: int
    request_timeout_s: float
    dns_timeout_s: float
    max_segment_bytes: int
    quick_range_bytes: int | None
    pace_s: float
    families: tuple[int, ...]
    seed: int | None = None
    screen_only: bool = False


@dataclass
class Job:
    segment: Segment
    address: str
    span: ByteRange | None
    profiles: set[str] = field(default_factory=set)
    segments: dict[int, Segment] = field(default_factory=dict)
    url: str = ""
    video: dict[tuple[str | None, int], Segment] = field(default_factory=dict)
    initialisation_for: set[tuple[str | None, int]] = field(default_factory=set)


def plan(segments: tuple[Segment, ...], endpoints: dict[str, dict[str, list[str]]],
         quick_range: int | None, *, hashes: bool = False) -> list[Job]:
    unique: dict[tuple, Job] = {}

    def add(segment, url, span, is_initialisation):
        resource = https_url(url)
        for profile, addresses in endpoints.get(resource.hostname, {}).items():
            for address in addresses:
                address = str(ip_address(address))
                key = (resource.hostname, resource.port or 443, resource.path or "/", resource.query, address, span)
                job = unique.setdefault(key, Job(segment, address, span, url=url))
                job.profiles.add(profile)
                identity = (segment.pathway_id, segment.sequence)
                if is_initialisation:
                    job.initialisation_for.add(identity)
                else:
                    job.segments[segment.sequence] = segment
                    job.video[identity] = segment

    for segment in segments:
        add(segment, segment.url, segment.request_range(quick_range), False)
    if hashes:
        for segment in segments:
            if segment.initialisation:
                add(segment, segment.initialisation.url, segment.initialisation.span, True)
    return list(unique.values())


def _sample_record(job: Job, transfer: Transfer, is_quick: bool) -> dict:
    complete = transfer.status == "complete" and transfer.tls_verified and (
        transfer.route.status == "physical_socket_verified"
    )
    segments = []
    for segment in (job.video or job.segments).values():
        full_segment = complete and (not is_quick or job.span == segment.span or (
            segment.span is None and job.span and transfer.headers.get("content-range", "").endswith(
                f"/{job.span.length}")
        ))
        segments.append({"sequence": segment.sequence, "duration_s": segment.duration,
                         "pathway_id": segment.pathway_id,
                         "complete_segment": full_segment,
                         "download_to_duration": transfer.total_s / segment.duration if full_segment else None})
    return transfer.record() | {
        "address": job.address, "family": ip_address(job.address).version, "profiles": sorted(job.profiles),
        "requested_range": asdict(job.span) if job.span else None, "segments": segments, "usable": complete,
        "initialisation_for": [{"pathway_id": path, "sequence": sequence}
                               for path, sequence in sorted(job.initialisation_for,
                                                            key=lambda member: (member[0] or "", member[1]))],
    }


def _segment_record(segment: Segment) -> dict:
    initial = segment.initialisation
    return {"hostname": segment.hostname, "pathway_id": segment.pathway_id, "sequence": segment.sequence,
            "duration_s": segment.duration, "start_s": segment.start_s,
            "discontinuity_sequence": segment.discontinuity_sequence, "discontinuity": segment.discontinuity,
            "program_date_time": segment.program_date_time, "byterange": asdict(segment.span) if segment.span else None,
            "initialisation": {"hostname": https_url(initial.url).hostname,
                               "byterange": asdict(initial.span) if initial.span else None} if initial else None}


def _pathways(sample):
    return dict.fromkeys(row["pathway_id"] for row in (*sample["segments"], *sample["initialisation_for"]))


def object_equivalence(segments: tuple[Segment, ...], samples: list[dict]) -> list[dict]:
    results = []
    for sequence in dict.fromkeys(part.sequence for part in segments):
        paired = [part for part in segments if part.sequence == sequence]
        for role, references in (("video", "segments"), ("initialisation", "initialisation_for")):
            expected = {part.pathway_id for part in paired if role == "video" or part.initialisation}
            seen = {pathway: set() for pathway in expected}
            for sample in samples:
                digest = sample["sha256"]
                if sample["usable"] and digest:
                    for part in sample[references]:
                        if part["sequence"] == sequence:
                            seen[part["pathway_id"]].add(digest)
            unique = set().union(*seen.values())
            state = ("not_declared" if not expected else "different_bytes" if len(unique) > 1
                     else "byte_equivalent" if unique and all(seen.values()) and len(expected) > 1
                     else "verified_object" if unique and len(expected) == 1
                     else "partially_verified" if unique else "manifest_paired")
            results.append({"sequence": sequence, "role": role, "status": state,
                            "hashes": [{"pathway_id": path, "sha256": sorted(digests)}
                                       for path, digests in sorted(seen.items(), key=lambda item: item[0] or "")]})
    return results


def _schedule(jobs: list[Job], order, seed, number, label, family) -> list[Job]:
    by_sequence = {}
    for job in jobs:
        group = (not job.video, job.segment.sequence if job.video else 0)
        by_sequence.setdefault(group, []).append(job)
    return [job for (is_init, sequence), chunk in by_sequence.items()
            for job in candidate_order(chunk, order, seed, number, f"media|{label}|{family}|{int(is_init)}|{sequence}")]


def _pathway_ranks(rounds, pathways, families):
    paired = [{**row, "dns": [], "selected_segments_by_profile": {
        path: [part for part in row["selected_segments"] if part["pathway_id"] == path] for path in pathways},
               "samples": [sample | {"profiles": [pathway],
                                     "segments": [part for part in sample["segments"] if part["pathway_id"] == pathway]}
                           for sample in row["samples"] for pathway in pathways
                           if any(part["pathway_id"] == pathway for part in sample["segments"])]} for row in rounds]
    computed = rankings(paired, list(pathways), families, False)
    return {family: [{"pathway_id": row.pop("profile"), **row} for row in entries] for family, entries in computed.items()}


def _dns_round(result, hosts, candidates, kinds, dns, interface, order, seed, progress):
    endpoints = {host: {profile.id: [] for profile in candidates} for host in hosts}
    cut = set()
    for host, profiles in endpoints.items():
        for profile in candidate_order(candidates, order, seed, result["number"], f"dns|{result['group']}|{host}"):
            progress(f"Round {result['number']} · DNS {profile.id} · {host}")
            for kind in kinds:
                lookup = dns.lookup(host, kind, profile, interface)
                result["dns"].append(asdict(lookup))
                if lookup.status == "interrupted":
                    raise KeyboardInterrupt
                family = RECORD_FAMILIES[kind]
                if lookup.status == "budget_limited":
                    cut.add(family)
                if interface.supports(family):
                    profiles[profile.id].extend(sorted(
                        (peer for peer in lookup.addresses if ip_address(peer).version == family), key=ip_address))
    return endpoints, cut


def _job_record(job):
    return {"hostname": https_url(job.url).hostname, "edge_ip": job.address, "profiles": sorted(job.profiles),
            "range": asdict(job.span) if job.span else None,
            "video": [{"pathway_id": path, "sequence": sequence} for path, sequence in job.video],
            "initialisation": [{"pathway_id": path, "sequence": sequence}
                               for path, sequence in sorted(job.initialisation_for,
                                                            key=lambda member: (member[0] or "", member[1]))]}


def _download_family(family, jobs, result, settings, http, interface, order, seed, hashes, progress):
    jobs = _schedule(jobs, order, seed, result["number"], result["group"], family)
    budget = http.budget
    cap = settings.max_segment_bytes
    request_caps = [job.span.length if job.span else cap for job in jobs if not job.span or job.span.length <= cap]
    worst_case = sum(request_caps)
    admitted = family not in result["budget_cut_families"] and budget.fits(worst_case, len(request_caps))
    evidence = {"family": family, "status": "admitted" if admitted else "deferred_budget",
                "required_bytes": worst_case, "required_requests": len(request_caps),
                "available_bytes": budget.remaining, "available_requests": budget.remaining_requests,
                "jobs": [_job_record(job) for job in jobs]}
    result["admission"].append(evidence)
    if not admitted:
        if family not in result["budget_cut_families"]:
            result["budget_cut_families"].append(family)
        return False
    for offset, job in enumerate(jobs, 1):
        host = https_url(job.url).hostname
        progress(f"Round {result['number']} · IPv{family} · download {offset}/{len(jobs)} · {job.address}")
        try:
            if job.span and job.span.length > cap:
                transfer = Transfer(host, RouteEvidence(requested_interface=interface.index, target_ip=job.address),
                                    status="payload_limit", detail="The declared range exceeds the object cap.")
            else:
                kwargs = {"hash_body": True} if hashes else {}
                transfer, _, _ = http.request(job.url, "segment" if job.video else "initialisation",
                                              job.span.length if job.span else cap, interface=interface,
                                              peer=job.address, span=job.span, **kwargs)
        except BudgetExhausted as error:
            transfer = Transfer(host, RouteEvidence(requested_interface=interface.index, target_ip=job.address),
                                status="skipped_budget", detail=str(error))
        sample = _sample_record(job, transfer, settings.quick_range_bytes is not None)
        result["samples"].append(sample)
        if transfer.status == "interrupted":
            evidence["status"] = "interrupted"
            raise KeyboardInterrupt
        if transfer.status in {"budget_limited", "skipped_budget"}:
            evidence["status"] = "interrupted_budget"
            result["budget_cut_families"].append(family)
            return False
        if settings.pace_s:
            time.sleep(settings.pace_s)
    evidence["status"] = "finished"
    return True


def _group_result(number, label):
    return {"number": number, "group": label, "dns": [], "samples": [], "asset": None, "selected_segments": [],
            "comparable_families": [], "budget_cut_families": [], "error": None, "admission": [], "equivalence": {}}


def _execute_rounds(result_context, settings, experiment, groups, discovery, dns, http, interface, manual,
                    seed, progress):
    screen = experiment.screen_hostname if experiment else SCREEN_HOST if settings.screen_only else None
    kinds = experiment.record_types if experiment else ("A", "AAAA")
    order = experiment.order if experiment else "random"
    pathways = experiment.selection.pathways if experiment else ()
    hashes = bool(experiment and (experiment.verify_hashes or len(pathways) > 1))
    steering_only = bool(experiment and experiment.steering.only)
    all_rounds = result_context["rounds"]
    for number in range(1, settings.rounds + 1):
        primary = _group_result(number, groups[0][0])
        all_rounds.append(primary)
        segments = ()
        if not screen:
            progress(f"Round {number}/{settings.rounds} · finding a public trailer")
            try:
                kwargs = {"selection": experiment.selection, "steering": experiment.steering,
                          "record_types": kinds} if experiment else {}
                trailer = discovery.choose(manual, settings.segments, **kwargs)
            except BudgetExhausted as error:
                primary["error"] = str(error)
                primary["budget_cut_families"] = list(settings.families)
                break
            except PrestoError as error:
                primary["error"] = str(error)
                if experiment and experiment.selection.programme_id:
                    break
                continue
            segments = trailer.segments
            primary["asset"] = trailer.public_record()
            primary["selected_segments"] = [_segment_record(part) for part in segments]
            steering = primary["asset"].get("steering_observation")
            if steering and steering["stop_reason"] == "interrupted":
                raise KeyboardInterrupt
            if steering_only:
                continue
        hosts = ([screen] if screen else list(dict.fromkeys(
            [part.hostname for part in segments] + [https_url(part.initialisation.url).hostname
                                                    for part in segments if hashes and part.initialisation])))
        for group_index, (label, candidates) in enumerate(groups):
            result = primary
            if group_index:
                result = _group_result(number, label) | {"asset": primary["asset"],
                                                        "selected_segments": primary["selected_segments"]}
                all_rounds.append(result)
            plain = next((profile for profile in candidates if profile.transport == "udp"), None)
            if result_context["unbound_dns_control"] is None and plain is not None:
                control = dns.lookup(hosts[0], kinds[0], plain, None, fallback=False)
                result_context["unbound_dns_control"] = asdict(control)
                if control.status == "interrupted":
                    raise KeyboardInterrupt
            endpoints, cut = _dns_round(result, hosts, candidates, kinds, dns, interface, order, seed, progress)
            result["budget_cut_families"] = sorted(cut)
            if screen:
                continue
            jobs = plan(segments, endpoints, settings.quick_range_bytes, hashes=hashes)
            for family in settings.families:
                if not interface.supports(family):
                    result["admission"].append({"family": family, "status": "interface_unavailable", "jobs": []})
                    continue
                family_jobs = [job for job in jobs if ip_address(job.address).version == family]
                finished = _download_family(family, family_jobs, result, settings, http, interface, order, seed,
                                            hashes, progress)
                if hashes:
                    observations = [row for row in result["samples"] if row["family"] == family]
                    records = object_equivalence(segments, observations)
                    result["equivalence"][str(family)] = records
                    if len(pathways) > 1:
                        finished = finished and all(row["status"] in {"byte_equivalent", "not_declared"}
                                                    for row in records)
                if finished:
                    result["comparable_families"].append(family)


def _attribution(rounds, external):
    interrupted = False
    observed = {}
    for round_ in rounds:
        for sample in round_["samples"]:
            peer = sample["route"]["peer_ip"] if sample["route"]["status"] == "physical_socket_verified" else None
            extra = None
            if external and peer and sample["tls_verified"] and not interrupted:
                if peer not in observed:
                    observed[peer] = external.edge(peer)
                extra = observed[peer]
                interrupted = extra["status"] == "interrupted"
            base = identify(sample, round_["dns"], extra)
            sample["attribution"] = [base | {"pathway_id": pathway} for pathway in _pathways(sample)]
    return interrupted


def run(settings: Settings, environment: Environment, selector: str | None, profiles: list[Profile],
        manual: str | None, progress: Callable[[str], None] = lambda _: None,
        *, unavailable_profiles: tuple[str, ...] = (), experiment: MeasurementPlan | None = None,
        budget: Budget | None = None, attribution_cache: Path | None = None) -> dict:
    interface = environment.select(selector)
    seed = settings.seed if settings.seed is not None else randbits(32)
    rng = random.Random(seed)
    budget = budget if budget is not None else Budget(settings.max_bytes, settings.max_requests)
    http = Https(budget, settings.request_timeout_s)
    dns = Dns(http, settings.dns_timeout_s, settings.pace_s)
    discovery = Discovery(http, dns, interface, profiles, rng)
    started = datetime.now(timezone.utc)
    by_id = {profile.id: profile for profile in profiles}
    groups = ([(group.id, [by_id[key] for key in group.profiles]) for group in experiment.groups]
              if experiment else [("default", profiles)])
    result = {"rounds": [], "unbound_dns_control": None}
    interrupted = False
    try:
        _execute_rounds(result, settings, experiment, groups, discovery, dns, http, interface, manual, seed, progress)
    except KeyboardInterrupt:
        interrupted = True
        if result["rounds"]:
            active = result["rounds"][-1]
            active["error"] = "The measurement was interrupted."
            for admission in active["admission"]:
                if admission["status"] == "admitted":
                    admission["status"] = "interrupted"
    rounds = result["rounds"]
    external = None
    if not interrupted and experiment and experiment.external_attribution and attribution_cache:
        own = [address for item in environment.interfaces for address in item.addresses]
        own.extend(sample["route"]["source_ip"] for round_ in rounds for sample in round_["samples"]
                   if sample["route"]["source_ip"])
        external = NetworkLookup(http, attribution_cache, own)
    try:
        interrupted |= _attribution(rounds, external)
    except KeyboardInterrupt:
        interrupted = True
    finally:
        if external:
            try:
                external.save()
            except OSError:
                discovery.issues.append("The attribution cache could not be saved.")
    report = result | {
        "schema_version": 3, "presto_version": __version__, "started_utc": started.isoformat(),
        "finished_utc": datetime.now(timezone.utc).isoformat(), "settings": asdict(settings) | {"seed": seed},
        "measurement_plan": experiment.record() if experiment and not manual else None,
        "manual_source": manual is not None, "interrupted": interrupted,
        "interface": asdict(interface), "network": asdict(environment), "upstream_path": "unverified",
        "resolver_profiles": [asdict(profile) | {"id": profile.id} for profile in profiles],
        "discovery_http": discovery.http_log, "discovery_dns": [asdict(lookup) for lookup in discovery.dns_log],
        "discovery_issues": discovery.issues, "dns_summary": answer_changes(rounds), "budget": budget.public_record(),
    }
    screen = experiment.screen_hostname if experiment else SCREEN_HOST if settings.screen_only else None
    report["rankings"] = {}
    if screen:
        shortlist = {"4": set(), "6": set()}
        for round_ in rounds:
            for lookup in round_["dns"]:
                if lookup["status"] == "resolved":
                    shortlist[str(RECORD_FAMILIES[lookup["record_type"]])].add(lookup_profile(lookup))
        report["screening"] = {"hostname": screen, "unavailable_profiles": list(unavailable_profiles),
                               "shortlist": {family: sorted(ids) for family, ids in shortlist.items()}}
    elif not experiment or not experiment.steering.only:
        all_rankings, pathways = {}, {}
        for label, candidates in groups:
            group_rounds = [row | {"samples": [sample for sample in row["samples"] if sample["segments"]]}
                            for row in rounds if row["group"] == label]
            all_rankings[label] = rankings(group_rounds, [profile.id for profile in candidates], settings.families,
                                           settings.quick_range_bytes is not None)
            if experiment and len(experiment.selection.pathways) > 1:
                pathways[label] = _pathway_ranks(group_rounds, experiment.selection.pathways, settings.families)
        report["group_rankings"] = all_rankings
        report["pathway_rankings"] = pathways
        if len(groups) == 1:
            report["rankings"] = next(iter(all_rankings.values()))
    return report
