import argparse
import json
import math
import sys
from collections import Counter
from contextlib import nullcontext
from datetime import datetime
from pathlib import Path
from secrets import randbits

from rich import box
from rich.console import Console
from rich.progress import Progress, SpinnerColumn, TextColumn
from rich.table import Table
from rich.text import Text

from presto import __version__
from presto.benchmark import Settings, run
from presto.dns import Profile, profiles, resolvers
from presto.ledger import Ledger, SharedBudget
from presto.measurement import (
    DEFAULT_CONTROLS,
    MIB,
    PATHWAYS,
    RECORD_FAMILIES,
    SCREEN_HOST,
    Group,
    MeasurementPlan,
    Selection,
    SteeringOptions,
    hostname,
)
from presto.model import PrestoError, address_issue, https_url
from presto.report import summarise, write_csv, write_json
from presto.statistics import lookup_profile
from presto.windows import inventory

_DEFAULT_RESOLVERS = ["chongqing", "hinet"]
_MODES = {"quick": (1, 1, 12, 45, 8), "standard": (3, 2, 256, 180, 15)}
_FAMILIES = {"ipv4": (4,), "ipv6": (6,), "both": (4, 6)}
_ATTRIBUTION_CACHE = Path("results") / "attribution-cache.json"


def number(minimum, maximum, convert):
    def parse(value: str):
        try:
            parsed = convert(value)
            if not math.isfinite(parsed) or not minimum <= parsed <= maximum:
                raise ValueError
        except (ValueError, OverflowError):
            raise argparse.ArgumentTypeError(f"Enter a number from {minimum} to {maximum}.") from None
        return parsed
    return parse


def parser() -> argparse.ArgumentParser:
    command = argparse.ArgumentParser(prog="presto", description="DNS and Apple TV trailer CDN diagnostics for Windows.")
    command.add_argument("--version", action="version", version=f"Presto {__version__}")
    sub = command.add_subparsers(dest="command", required=True)
    sub.add_parser("resolvers", help="List resolver candidates, transports and sources.")
    doctor = sub.add_parser("doctor", help="Inspect local adapters and possible proxy interference.")
    doctor.add_argument("--interface", help="Select an active physical interface by index or name.")
    bench = sub.add_parser("benchmark", help="Measure DNS and serial public HLS downloads.")
    _benchmark_arguments(bench)
    draft = sub.add_parser("plan", help="Save an experiment plan without accessing the network.")
    _benchmark_arguments(draft)
    ledger = sub.add_parser("ledger", help="Create or inspect a shared measurement budget.")
    actions = ledger.add_subparsers(dest="action", required=True)
    create = actions.add_parser("create", help="Create a new shared budget file.")
    create.add_argument("path", type=Path)
    create.add_argument("--max-mib", type=number(1, 4096, int), default=256)
    create.add_argument("--max-requests", type=number(1, 5000, int), default=500)
    status = actions.add_parser("status", help="Show confirmed and conservatively reserved usage.")
    status.add_argument("path", type=Path)
    overview = sub.add_parser("summarise", help="Compare compatible local JSON report windows.")
    overview.add_argument("reports", type=Path, nargs="+")
    overview.add_argument("--json", type=Path)
    return command


def _benchmark_arguments(bench):
    bench.add_argument("--mode", choices=_MODES, help="Quick ranges or standard complete segments.")
    bench.add_argument("--interface", help="Select an active physical interface by index or name.")
    selection = bench.add_mutually_exclusive_group()
    bench.add_argument("--resolver", action="append", choices=resolvers(), metavar="ID",
                       help="Select or narrow to a resolver ID, repeatable. Default: chongqing and hinet.")
    selection.add_argument("--all-resolvers", action="store_true",
                           help="Screen the whole DNS catalogue in quick mode without media requests.")
    selection.add_argument("--from-screen", type=Path, metavar="JSON",
                           help="Use the eligible DNS profiles from a quick screen in standard mode.")
    bench.add_argument("--transport", action="append", choices=("udp", "tcp", "doh", "dot"),
                       help="Select a DNS transport, repeatable. Default: UDP with TCP fallback.")
    bench.add_argument("--family", choices=_FAMILIES, help="CDN transfer address family. Defaults to the record types.")
    bench.add_argument("--resolver-family", choices=_FAMILIES, help="DNS endpoint address family. Default: IPv4.")
    bench.add_argument("--record-type", action="append", choices=RECORD_FAMILIES,
                       help="Query A, AAAA or both. Repeatable.")
    source = bench.add_mutually_exclusive_group()
    source.add_argument("--hls", metavar="URL", help="Use a user-supplied public HTTPS HLS URL.")
    source.add_argument("--hls-file", type=Path, metavar="PATH", help="Read one public HTTPS HLS URL from a local file.")
    source.add_argument("--plan", type=Path, metavar="JSON", help="Replay a saved unsigned experiment plan.")
    bench.add_argument("--rounds", type=number(1, 30, int), help="Repeat the benchmark for this many rounds.")
    bench.add_argument("--segments", type=number(1, 20, int), help="Sample this many consecutive segments per round.")
    bench.add_argument("--max-mib", type=number(1, 4096, int), help="Maximum total HTTP response payload in MiB.")
    bench.add_argument("--max-requests", type=number(1, 5000, int), help="Maximum application-level network requests.")
    bench.add_argument("--timeout", type=number(0.25, 120, float), help="Deadline in seconds for each HTTPS request.")
    bench.add_argument("--dns-timeout", type=number(0.25, 30, float), help="Seconds per DNS attempt. Default: 3.")
    bench.add_argument("--segment-mib", type=number(1, 128, int), help="Maximum MiB per object. Default: 24.")
    bench.add_argument("--range-kib", type=number(16, 4096, int), help="Quick-mode range length in KiB. Default: 512.")
    bench.add_argument("--pace", type=number(0, 10, float), help="Seconds between probes. Default: 0.25.")
    bench.add_argument("--seed", type=number(0, 2**32 - 1, int), help="Repeat the local random selection and ordering.")
    bench.add_argument("--order", choices=("random", "listed", "alternating"),
                       help="Candidate order within a media sequence or DNS cohort.")
    bench.add_argument("--programme", metavar="ID", help="Fix the public catalogue programme.")
    bench.add_argument("--preview", metavar="ID", help="Fix a preview within the selected programme.")
    bench.add_argument("--stable-variant", metavar="ID", help="Select a stable video variant.")
    bench.add_argument("--resolution", metavar="WIDTHxHEIGHT", help="Require an exact video resolution.")
    bench.add_argument("--codecs", help="Require the specified HLS codec identifier(s).")
    bench.add_argument("--video-range", choices=("SDR", "PQ", "HLG"))
    bench.add_argument("--pathway", choices=PATHWAYS, action="append", help="Select or compare pathways. Repeatable.")
    bench.add_argument("--sequence", type=number(0, 2**53 - 1, int), action="append", help="Fix a sequence. Repeatable.")
    bench.add_argument("--profile", action="append", help="Choose an exact resolver profile. Repeatable.")
    bench.add_argument("--group", action="append", metavar="NAME=ID,ID", help="Create a resolver group. Repeatable.")
    bench.add_argument("--control-profile", action="append", help="Add a control to every group. Repeatable.")
    bench.add_argument("--screen-host", metavar="HOST", help="Run a DNS-only screen for this hostname.")
    bench.add_argument("--save-plan", type=Path, metavar="JSON", help="Write the unsigned plan to a new file.")
    bench.add_argument("--ledger", type=Path, metavar="PATH", help="Use an existing shared budget ledger.")
    bench.add_argument("--verify-hashes", action="store_true", help="Hash complete video and initialisation objects.")
    bench.add_argument("--external-attribution", action="store_true", help="Query public origin ASN data for edge peers.")
    bench.add_argument("--attribution-cache", type=Path, metavar="PATH", help="Local cache for enabled ASN lookups.")
    bench.add_argument("--steering-only", action="store_true", help="Observe steering without downloading video.")
    bench.add_argument("--steering-reloads", type=number(0, 5, int), help="Maximum reloads per master observation.")
    bench.add_argument("--steering-timeout", type=number(0.25, 30, float), help="Deadline per steering HTTPS request.")
    bench.add_argument("--steering-max-wait", type=number(0, 1800, float), help="Total TTL wait limit per observation.")
    bench.add_argument("--steering-pathway-hint", choices=PATHWAYS)
    bench.add_argument("--steering-throughput-hint", type=number(1, 2**53 - 1, int), metavar="BIT/S")
    bench.add_argument("--json", type=Path, metavar="PATH", help="Write JSON to this new file.")
    bench.add_argument("--csv", type=Path, metavar="PATH", help="Write CSV to this new file.")
    bench.add_argument("--no-export", action="store_true", help="Keep the terminal summary only.")


def _table(title: str, *columns: str) -> Table:
    table = Table(title=title, box=box.SIMPLE_HEAVY, header_style="bold cyan", collapse_padding=True)
    for column in columns:
        table.add_column(column, overflow="fold")
    return table


def _doctor(console: Console, environment, selector: str | None) -> None:
    selected = environment.select(selector)
    table = _table("Active physical interfaces", "Index", "Interface", "IPv4", "IPv6", "Selection")
    for interface in environment.interfaces:
        table.add_row(str(interface.index), Text(interface.name), "Yes" if interface.supports(4) else "No",
                      "Yes" if interface.supports(6) else "No", "Selected" if interface == selected else "")
    console.print(table)
    if environment.virtual_routes:
        descriptions = ", ".join(f"{route['interface']} ({route['prefix']})" for route in environment.virtual_routes)
        console.print(f"Virtual catch-all routes detected: {descriptions}", markup=False)
    if environment.proxy_enabled or environment.pac_present or environment.proxy_environment:
        console.print("Proxy or automatic proxy settings detected. Measurement sockets bypass explicit proxies.")
    console.print("Upstream path: unverified. The route inventory is read-only.")


def _list_resolvers(console: Console) -> None:
    table = _table("DNS resolver catalogue", "ID", "Operator / service", "Region", "Addresses", "Transports", "Sources")
    for provider in resolvers().values():
        transports = ", ".join(["UDP", "TCP"] + (["DoH"] if provider.doh else []) + (["DoT"] if provider.dot else []))
        table.add_row(provider.id, provider.name, provider.region, "\n".join(provider.addresses), transports,
                      Text("\n".join(provider.sources)))
    console.print(table)


def _screened(path: Path, valid_profiles: list[Profile], families: tuple[int, ...]) -> list[Profile]:
    try:
        with path.open(encoding="utf-8-sig") as stream:
            text = stream.read(8 * MIB + 1)
        if len(text) > 8 * MIB:
            raise ValueError
        report = json.loads(text)
        screen = report["screening"]
        if report["schema_version"] not in (2, 3) or not hostname(screen["hostname"]):
            raise ValueError
        entries = [screen["shortlist"][str(family)] for family in families]
        if any(not isinstance(group, list) or any(not isinstance(value, str) for value in group)
               for group in entries):
            raise ValueError
        requested = {value for group in entries for value in group}
    except (OSError, ValueError, KeyError, TypeError):
        raise PrestoError("Choose a JSON report from a supported DNS screen.") from None
    selected = [profile for profile in valid_profiles if profile.id in requested]
    if requested != {profile.id for profile in selected}:
        raise PrestoError("The screening report identifies a resolver profile absent from this catalogue.")
    if not selected:
        raise PrestoError("The screening report has no eligible profiles for the chosen CDN address family.")
    return selected


def _catalogue_profiles():
    return {item.id: item for item in profiles(list(resolvers().values()), ["udp", "tcp", "doh", "dot"], [4, 6])}


def _groups(args, selected):
    controls = tuple(dict.fromkeys(args.control_profile or (DEFAULT_CONTROLS if args.group else ())))
    if args.group:
        if any((args.profile, args.resolver, args.from_screen, args.all_resolvers, args.transport, args.resolver_family)):
            raise PrestoError("Choose explicit groups or another resolver selection.")
        groups = []
        for entry in args.group:
            label, equals, values = entry.partition("=")
            identifiers = [value.strip() for value in values.split(",")]
            if not equals or len(set(identifiers)) != len(identifiers):
                raise PrestoError("Use NAME=PROFILE,PROFILE for each group.")
            groups.append(Group(label, tuple(dict.fromkeys((*identifiers, *controls)))))
        return tuple(groups), controls
    identifiers = tuple(dict.fromkeys((*[profile.id for profile in selected], *controls)))
    controls = controls or tuple(item for item in DEFAULT_CONTROLS if item in identifiers)
    return (Group("default", identifiers),), controls


def _plan_from_flags(args, settings, selected):
    paths = tuple(args.pathway or ())
    screen_host = None
    if settings.screen_only:
        if len(paths) > 1 or (args.screen_host and paths):
            raise PrestoError("Choose one pathway or one explicit DNS screen hostname.")
        screen_host = args.screen_host or (f"vod-{paths[0]}-aoc.tv.apple.com" if paths else SCREEN_HOST)
        paths = ()
    resolution = None
    if args.resolution:
        try:
            resolution = tuple(map(int, args.resolution.lower().split("x")))
        except ValueError:
            raise PrestoError("Use a resolution such as 3840x1600.") from None
    selection = Selection(args.programme, args.preview, args.stable_variant, resolution, args.codecs,
                          args.video_range, paths, tuple(args.sequence or ()))
    if args.sequence and args.segments:
        raise PrestoError("Choose fixed sequences or a sampled segment count.")
    steering = SteeringOptions(args.steering_reloads or 0, args.steering_timeout or 8,
                               args.steering_max_wait if args.steering_max_wait is not None else 600,
                               args.steering_pathway_hint, args.steering_throughput_hint, args.steering_only)
    groups, controls = _groups(args, selected)
    return MeasurementPlan(
        groups, settings.seed, selection=selection, controls=controls, mode=settings.mode, rounds=settings.rounds,
        segments=settings.segments or 1, families=settings.families,
        record_types=tuple(dict.fromkeys(args.record_type or RECORD_FAMILIES)), order=args.order or "random",
        screen_hostname=screen_host, max_bytes=settings.max_bytes, max_requests=settings.max_requests,
        request_timeout_s=settings.request_timeout_s, dns_timeout_s=settings.dns_timeout_s,
        max_segment_bytes=settings.max_segment_bytes, quick_range_bytes=settings.quick_range_bytes,
        pace_s=settings.pace_s, verify_hashes=args.verify_hashes, steering=steering,
        external_attribution=args.external_attribution,
    )


def _settings(experiment):
    return Settings(experiment.mode, experiment.rounds, 0 if experiment.screen_hostname else experiment.segments,
                    experiment.max_bytes, experiment.max_requests, experiment.request_timeout_s, experiment.dns_timeout_s,
                    experiment.max_segment_bytes, experiment.quick_range_bytes, experiment.pace_s, experiment.families,
                    experiment.seed, screen_only=experiment.screen_hostname is not None)


def _configuration(args) -> tuple[Settings, list[Profile], str | None, list[tuple[Path, object]], tuple[str, ...]]:
    catalogue = resolvers()
    valid = _catalogue_profiles()
    unavailable = ()
    if args.plan:
        operational = {"command", "plan", "json", "csv", "no_export", "interface", "ledger", "attribution_cache"}
        if args.command == "plan" or any(value is not None and value is not False for key, value in vars(args).items()
                                          if key not in operational):
            raise PrestoError("Replay a saved plan with output, interface, cache or ledger options only.")
        experiment = MeasurementPlan.read(args.plan)
        manual = None
    else:
        screen = args.all_resolvers or bool(args.screen_host)
        mode = args.mode or ("standard" if args.command == "plan" and not screen else "quick")
        rounds, segments, limit, requests, timeout = _MODES[mode]
        if screen and (mode != "quick" or args.hls or args.hls_file or args.segments or args.range_kib):
            raise PrestoError("DNS screening uses quick mode and DNS only.")
        if args.all_resolvers and (args.resolver or args.profile):
            raise PrestoError("Choose the whole catalogue or selected resolvers.")
        if args.from_screen and (mode != "standard" or args.transport or args.resolver_family or args.profile):
            raise PrestoError("Import the screening profiles in standard mode with their original DNS transports.")
        if args.profile and (args.resolver or args.transport or args.resolver_family):
            raise PrestoError("Choose exact profiles or resolver and transport filters.")
        if args.range_kib and mode == "standard":
            raise PrestoError("A byte range override applies to quick mode only.")
        quick_range = (args.range_kib or 512) * 1024 if mode == "quick" and not screen else None
        kinds = tuple(dict.fromkeys(args.record_type or RECORD_FAMILIES))
        families = _FAMILIES[args.family] if args.family else tuple(RECORD_FAMILIES[name] for name in kinds)
        settings = Settings(mode, args.rounds or rounds, 0 if screen else (args.segments or segments),
                            (args.max_mib or limit) * MIB, args.max_requests or (96 if screen else requests),
                            args.timeout or timeout, args.dns_timeout or 3.0, (args.segment_mib or 24) * MIB,
                            quick_range, args.pace if args.pace is not None else 0.25, families,
                            args.seed if args.seed is not None else randbits(32), screen_only=screen)
        if args.from_screen:
            selected = _screened(args.from_screen, list(valid.values()), settings.families)
            if args.resolver:
                if set(args.resolver) - {profile.resolver for profile in selected}:
                    raise PrestoError("No eligible screening profile for a selected resolver.")
                selected = [profile for profile in selected if profile.resolver in args.resolver]
        elif args.profile:
            try:
                selected = [valid[key] for key in args.profile]
            except KeyError:
                raise PrestoError("A selected resolver profile is absent from the catalogue.") from None
        elif args.group:
            selected = []
        else:
            chosen = ([*catalogue.values()] if args.all_resolvers else
                      [catalogue[key] for key in dict.fromkeys(args.resolver or _DEFAULT_RESOLVERS)])
            transports = list(dict.fromkeys(args.transport or ["udp"]))
            endpoint_families = _FAMILIES[args.resolver_family or "ipv4"]
            selected = profiles(chosen, transports, endpoint_families)
            if args.all_resolvers:
                available = {profile.id for profile in selected}
                unavailable = tuple(key for provider in chosen for transport in transports
                                    for family in endpoint_families
                                    if (key := f"{provider.id}/{transport}/{family}") not in available)
            elif any(not any(profile.resolver == provider.id for profile in selected) for provider in chosen):
                raise PrestoError("A chosen resolver has no published endpoint for the selected options.")
        experiment = _plan_from_flags(args, settings, selected)
        manual = args.hls
        if args.hls_file:
            try:
                with args.hls_file.open(encoding="utf-8-sig") as source:
                    manual = source.read(16_385).strip()
                if len(manual) > 16_384 or not manual:
                    raise ValueError
            except (OSError, ValueError):
                raise PrestoError("Could not read one public HTTPS HLS URL from the supplied file.") from None
        if manual is not None:
            https_url(manual)
            if experiment.selection.programme_id or args.save_plan or args.command == "plan":
                raise PrestoError("Manual URLs are available for immediate trials. Saved plans use catalogue selectors.")
    try:
        selected = [valid[key] for key in dict.fromkeys(key for group in experiment.groups for key in group.profiles)]
    except KeyError:
        raise PrestoError("A plan or group refers to an unavailable resolver profile.") from None
    args.experiment = experiment
    if args.attribution_cache and not experiment.external_attribution:
        raise PrestoError("Enable external attribution before choosing a cache.")
    if args.no_export and (args.json or args.csv):
        raise PrestoError("Choose file export or --no-export.")
    output = []
    if args.command == "benchmark" and not args.no_export:
        if not (args.json or args.csv):
            base = Path("results") / datetime.now().strftime("presto-%Y%m%d-%H%M%S-%f")
            args.json, args.csv = base.with_suffix(".json"), base.with_suffix(".csv")
        output = [(path, write) for path, write in ((args.json, write_json), (args.csv, write_csv)) if path]
    destinations = [path.resolve() for path, _ in output] + ([args.save_plan.resolve()] if args.save_plan else [])
    operational = []
    if args.ledger:
        ledger = args.ledger.resolve()
        operational.extend((ledger, ledger.with_name(ledger.name + ".lock")))
    if args.command == "benchmark" and experiment.external_attribution:
        operational.append((args.attribution_cache or _ATTRIBUTION_CACHE).resolve())
    if (len(set(destinations + operational)) != len(destinations + operational) or
            any(path.exists() for path in destinations)):
        raise PrestoError("Choose distinct, new destinations for plans and reports.")
    return _settings(experiment), selected, manual, output, unavailable


def _value(value, places=1) -> str:
    return "—" if value is None else f"{value:.{places}f}"


def _percent(value) -> str:
    return "—" if value is None else f"{value:.0%}"


def _lookup_cell(lookup: dict) -> str:
    steps = [f"{item['transport'].upper()} {item['status'].replace('_', ' ')}" for item in lookup["attempts"]]
    if lookup["profile"]["transport"] == "udp" and any(a["transport"] == "tcp" for a in lookup["attempts"]):
        steps = [step.replace("TCP ", "TCP fallback ", 1) if step.startswith("TCP ") else step for step in steps]
    issues = sorted({issue.replace("_", " ") for attempt in lookup["attempts"] for issue in attempt["issues"]})
    outcome = lookup["status"].replace("_", " ")
    addresses = len(lookup["addresses"])
    text = f"{outcome}{f' ({addresses})' if addresses else ''} · {lookup['elapsed_ms']:.0f} ms"
    return "\n".join([text, *steps, *issues])


def _dns_table(console: Console, round_: dict, names: dict[str, str]) -> None:
    by_profile = {}
    for lookup in round_["dns"]:
        by_profile.setdefault((lookup_profile(lookup), lookup["name"]), {})[lookup["record_type"]] = lookup
    if not by_profile:
        return
    table = _table(f"Round {round_['number']} · {round_.get('group', 'default')} · DNS query outcomes",
                   "Resolver / ID", "DNS server", "A", "AAAA")
    show_hosts = len({host for _, host in by_profile}) > 1
    for (profile, host), answers in sorted(by_profile.items()):
        resolver = profile.split("/", 1)[0]
        address = next(iter(answers.values()))["profile"]["address"]
        table.add_row(Text(f"{names.get(resolver, resolver)}\n{profile}" + (f"\n{host}" if show_hosts else "")),
                      address, *(_lookup_cell(answers[kind]) if kind in answers else "—" for kind in ("A", "AAAA")))
    console.print(table)


def _summary(console: Console, report: dict) -> bool:
    screening = report.get("screening")
    standard = report["settings"]["mode"] == "standard"
    plan = report.get("measurement_plan") or {}
    steering_only = (plan.get("steering") or {}).get("only") or not report.get("group_rankings")
    names = {key: resolver.name for key, resolver in resolvers().items()}
    columns = ["#/seq", "CDN address", "Outcome"]
    columns += (["s net/media", "Time ×"] if standard else ["Bytes", "Total s"])
    columns.append("Mbps net/body")
    nodes = _table("CDN observations", *columns)
    bound, sample_count = 0, 0
    ratios = []
    dns_statuses, dns_issues, dns_routes = Counter(), Counter(), Counter()
    for round_ in report["rounds"]:
        number, asset = round_["number"], round_["asset"]
        if asset:
            variant = asset["variant"]
            pixels = " × ".join(map(str, variant["resolution"] or ())) or "Unspecified resolution"
            console.print(Text(f"Round {number} · {asset['programme']} · {asset['preview']}\n"
                               f"{pixels} · {variant['selection']} · {variant['codecs'] or 'Codec unspecified'} · "
                               f"{variant['pathway_id'] or 'Unlabelled pathway'} · {variant['hostname']}"))
        if round_["error"]:
            console.print(f"Round {number}: {round_['error']}", markup=False)
        if round_.get("budget_cut_families"):
            families = ", ".join(f"IPv{family}" for family in round_["budget_cut_families"])
            outcome = "screening incomplete" if screening else "excluded from ranking"
            console.print(f"Round {number} · budget cut ({families}) · {outcome}.", style="yellow")
        for admission in round_.get("admission", []):
            if admission["status"] == "deferred_budget":
                console.print(f"Round {number} · IPv{admission['family']} deferred · "
                              f"{admission['required_bytes']:,}/{admission['available_bytes']:,} bytes · "
                              f"{admission['required_requests']}/{admission['available_requests']} requests")
        for family, objects in round_.get("equivalence", {}).items():
            states = Counter(item["status"].replace("_", " ") for item in objects)
            console.print(f"Round {number} · IPv{family} object verification · " +
                          ", ".join(f"{state} {count}" for state, count in states.items()))
        steering = asset.get("steering_observation") if asset else None
        if steering:
            console.print(f"Steering · {steering['stop_reason'].replace('_', ' ')}")
            for item in steering["observations"]:
                priority = " → ".join(item.get("pathway_priority") or [])
                console.print(Text(f"{item['kind']} · {item['status']} · TTL {item.get('ttl')} · {priority}"))
        _dns_table(console, round_, names)
        for lookup in round_["dns"]:
            dns_statuses[lookup["status"]] += 1
            for attempt in lookup["attempts"]:
                dns_routes[attempt["route"]["status"]] += 1
                dns_issues.update(attempt["issues"])
        for sample in round_["samples"]:
            sample_count += 1
            bound += sample["route"]["status"] == "physical_socket_verified"
            ratios.extend(part["download_to_duration"] for part in sample["segments"]
                          if part["download_to_duration"] is not None)
            rates = f"{_value(sample['end_to_end_mbps'])}/{_value(sample['payload_mbps'])}"
            for part in sample["segments"]:
                cells = [f"{number}/{part['sequence']}", sample["address"], sample["status"].replace("_", " ")]
                if standard:
                    times = f"{_value(sample['total_s'], 3)}/{_value(part['duration_s'], 3)}"
                    cells.extend([times, _value(part["download_to_duration"], 2)])
                else:
                    cells.extend([f"{sample['bytes_received']:,}", _value(sample["total_s"], 3)])
                nodes.add_row(*cells, rates)
            if not sample["segments"] and sample.get("initialisation_for"):
                outcome = sample["status"].replace("_", " ")
                times = [f"{_value(sample['total_s'], 3)}/—", "—"] if standard else [
                    f"{sample['bytes_received']:,}", _value(sample["total_s"], 3)]
                nodes.add_row(f"{number}/init", sample["address"], outcome, *times, rates)
    if sample_count:
        console.print(nodes)
        if standard:
            console.print("Net is end-to-end time or speed. Time × is the complete transfer time divided by media time.")
    if ratios:
        console.print(f"Complete segments: {min(ratios):.2f}–{max(ratios):.2f} × media duration.")
    any_rank = False
    rankings = report.get("group_rankings") or {"default": report["rankings"]}
    for group, family, rows in ((group, family, rows) for group, entries in rankings.items()
                                for family, rows in entries.items()):
        columns = ["Rank", "Resolver / ID", "HTTP OK", "OK/tried", "Mbps med/P10", "CV"]
        if standard:
            columns[2:2] = ["On time", "Med ×"]
        comparable = rows[0]["comparison_rounds"] if rows else 0
        table = _table(f"{group} · IPv{family} · all returned nodes · comparable rounds: {comparable}", *columns)
        best = _table(f"IPv{family} best observed nodes · diagnostics only", "Resolver / ID", "Host / IP",
                      "Rounds", "HTTP OK", "On time", "Med ×")
        for row in rows:
            any_rank |= row["rank"] is not None
            values = row["end_to_end_mbps"]
            resolver = row["profile"].split("/", 1)[0]
            identity = f"{names.get(resolver, resolver)}\n{row['profile']}"
            scope = "Provisional" if row["rank"] and row["provisional"] else ""
            if row["rank"] is None:
                scope = ("No comparable rounds" if not row["comparison_rounds"] else
                         "No completed downloads" if row["attempted"] else "No usable DNS address")
            label = Text(identity + (f"\n{scope}" if scope else ""))
            cells = [str(row["rank"]) if row["rank"] is not None else "—", label,
                     _percent(row["success_rate"]), f"{row['completed']}/{row['attempted']}",
                     f"{_value(values['median'])}/{_value(values['p10'])}", _value(values["cv"], 2)]
            if standard:
                cells[2:2] = [_percent(row["real_time_delivery_success_rate"]),
                              _value(row["round_median_delivery_ratio"]["median"], 2)]
            table.add_row(*cells)
            for node in row["best_observed_nodes"]:
                best.add_row(Text(identity), Text(f"{node['hostname']}\n{node['address']}"),
                             f"{node['observed_rounds']}/{node['eligible_rounds']}",
                             _percent(node["transfer_success_rate"]),
                             _percent(node["real_time_delivery_success_rate"]),
                             _value(node["download_to_duration"]["median"], 2))
        console.print(table)
        if standard and best.row_count:
            console.print(best)
    for group, families in report.get("pathway_rankings", {}).items():
        for family, rows in families.items():
            table = _table(f"{group} · IPv{family} · verified pathway comparisons", "Pathway", "Rank", "On time",
                           "HTTP OK", "Median ×", "Status")
            for row in rows:
                table.add_row(row["pathway_id"], str(row["rank"] or "—"),
                              _percent(row["real_time_delivery_success_rate"]), _percent(row["success_rate"]),
                              _value(row["round_median_delivery_ratio"]["median"], 2),
                              "Provisional" if row["rank"] and row["provisional"] else "")
            console.print(table)
    if screening:
        unavailable = screening["unavailable_profiles"]
        if unavailable:
            console.print(Text("No catalogue endpoint: " + ", ".join(unavailable)))
        for family, ids in screening["shortlist"].items():
            console.print(Text(f"IPv{family} eligible profiles ({len(ids)}): " + (", ".join(ids) or "None")))
        console.print("DNS screening used no media ranges and made no throughput-based exclusions.")
    elif steering_only:
        console.print("Steering observations record server priorities for this client request.")
    elif standard:
        console.print("On time is the real-time delivery success rate. Playback also depends on buffering.")
    else:
        console.print("Quick ranges assess connectivity. Sustained throughput and real-time delivery remain unmeasured.")
    control = report["unbound_dns_control"]
    if control and any("possible_fake_ip" in attempt["issues"] for attempt in control["attempts"]):
        console.print("The unbound DNS control returned a possible Fake-IP address.", style="yellow")
    if any(request["route"]["peer_ip"] and address_issue(request["route"]["peer_ip"]) == "possible_fake_ip"
           for request in report["discovery_http"]):
        console.print("Metadata discovery encountered a synthetic peer on the system route.", style="yellow")
    if dns_statuses:
        console.print("DNS outcomes: " + ", ".join(f"{key.replace('_', ' ')} {n}" for key, n in dns_statuses.items()))
    if dns_issues:
        console.print("DNS anomalies: " + ", ".join(f"{key.replace('_', ' ')} {n}" for key, n in dns_issues.items()),
                      style="yellow")
    dns_evidence = report.get("dns_summary", {})
    shared = dns_evidence.get("shared_nodes", [])
    changes = dns_evidence.get("address_set_changes", [])
    if shared or changes:
        console.print(f"DNS evidence · {len(shared)} shared-node observations · {len(changes)} changed address sets")
        if screening:
            for item in shared:
                console.print(Text(f"Round {item['round']} · {item['record_type']} · {item['edge_ip']} · "
                                   + ", ".join(item["profiles"])))
            for item in changes:
                sets = (" + ".join(answer["addresses"]) for answer in item["answer_sets"])
                console.print(Text(f"{item['profile']} · {item['record_type']} · " + " → ".join(sets)))
    console.print(f"Verified physical sockets: {dns_routes['physical_socket_verified']} DNS attempts and "
                  f"{bound}/{sample_count} CDN samples. Upstream path remains unverified.")
    budget = report["budget"]
    console.print(f"Application HTTP body {budget['bytes_received']:,}/{budget['max_bytes']:,} bytes · "
                  f"{sum(budget['requests'].values())}/{budget['max_requests']} requests")
    if budget.get("shared"):
        shared_budget = budget["shared"]
        console.print(f"Shared ledger · {shared_budget['confirmed_bytes']:,} confirmed bytes · "
                      f"{shared_budget['uncertain_reserved_bytes']:,} uncertain reserved bytes · "
                      f"{shared_budget['remaining_bytes']:,} bytes remaining")
    console.print("The comparison describes public trailers and leaves Apple TV programme playback quality unmeasured.")
    if steering_only and not screening:
        return any(any(item["status"] == "complete" for item in
                       ((row.get("asset") or {}).get("steering_observation") or {}).get("observations", []))
                   for row in report["rounds"])
    return any(screening["shortlist"].values()) if screening else any_rank


def _ledger_command(console, arguments):
    if arguments.action == "create":
        Ledger.create(arguments.path, arguments.max_mib * MIB, arguments.max_requests)
    with Ledger(arguments.path) as ledger:
        totals = ledger.totals()
    table = _table("Shared measurement budget", "Quantity", "Value")
    for key in ("confirmed_bytes", "uncertain_reserved_bytes", "remaining_bytes", "requests_used",
                "remaining_requests"):
        table.add_row(key.replace("_", " ").capitalize(), f"{totals[key]:,}")
    console.print(table)


def _summarise_command(console, arguments):
    result = summarise(arguments.reports)
    table = _table("Local report windows", "Input", "Schema", "Group", "Family", "Window start (UTC)", "Identity")
    for row in result["windows"]:
        identity = row["identity"]
        table.add_row(str(row["input"]), str(row["schema_version"]), row["group"], f"IPv{row['family']}",
                      row["started_utc"] or "—", identity["preview_id"] if identity else "Unmatched")
    console.print(table)
    for pair in result["paired_comparisons"]:
        controls = ", ".join(pair["common_controls"])
        left, right = map(_percent, pair["control_on_time_rates"])
        console.print(Text(f"IPv{pair['family']} · reports {pair['left'][0]} and {pair['right'][0]} · "
                           f"{controls} · on-time controls {left} / {right}"))
    console.print(f"{len(result['inputs'])} reports · {len(result['paired_comparisons'])} matched window pairs")
    if arguments.json:
        write_json(result, arguments.json)
        console.print(f"Saved {arguments.json.resolve()}", markup=False)


def main(argv: list[str] | None = None) -> int:
    arguments = parser().parse_args(argv)
    console = Console()
    errors = Console(stderr=True)
    try:
        if arguments.command == "resolvers":
            _list_resolvers(console)
            return 0
        if arguments.command == "doctor":
            _doctor(console, inventory(), arguments.interface)
            return 0
        if arguments.command == "ledger":
            _ledger_command(console, arguments)
            return 0
        if arguments.command == "summarise":
            _summarise_command(console, arguments)
            return 0
        settings, selected, manual, output, unavailable = _configuration(arguments)
        experiment = arguments.experiment
        if arguments.command == "plan" and not arguments.save_plan:
            raise PrestoError("Choose a new destination with --save-plan.")
        if arguments.save_plan:
            experiment.write(arguments.save_plan)
            console.print(f"Saved {arguments.save_plan.resolve()}", markup=False)
        if arguments.command == "plan":
            return 0
        environment = inventory()
        _doctor(console, environment, arguments.interface)
        if settings.screen_only:
            workload = f"DNS screening on {experiment.screen_hostname}"
        elif experiment.steering.only:
            workload = "Content Steering observations"
        else:
            workload = f"{len(experiment.selection.sequences) or settings.segments} segment(s) per round"
        console.print(f"Presto {settings.mode} · {settings.rounds} round(s) · {workload}")
        cache = arguments.attribution_cache or _ATTRIBUTION_CACHE
        ledger_scope = Ledger(arguments.ledger) if arguments.ledger else nullcontext()
        with ledger_scope as ledger, Progress(SpinnerColumn(), TextColumn("{task.description}"),
                                             console=console, transient=True) as progress:
            task = progress.add_task("Preparing the benchmark", total=None)
            budget = SharedBudget(settings.max_bytes, settings.max_requests, ledger) if ledger else None
            report = run(settings, environment, arguments.interface, selected, manual,
                         lambda status: progress.update(task, description=status), unavailable_profiles=unavailable,
                         experiment=experiment, budget=budget, attribution_cache=cache)
        success = _summary(console, report)
        for path, write in output:
            write(report, path)
            console.print(f"Saved {path.resolve()}", markup=False)
        return 130 if report["interrupted"] else 0 if success else 2
    except PrestoError as error:
        errors.print(f"Presto: {error}", markup=False, style="red")
        return 2
    except OSError:
        errors.print("Presto: A local measurement file could not be accessed.", style="red")
        return 2
    except KeyboardInterrupt:
        errors.print("Presto: Interrupted.", style="yellow")
        return 130


if __name__ == "__main__":
    sys.exit(main())
