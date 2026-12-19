import json
import math
import re
from dataclasses import asdict, dataclass, field, fields
from hashlib import sha256
from pathlib import Path

from presto.model import PrestoError

MIB = 1_048_576
PATHWAYS = ("ap", "fa", "ak")
RECORD_FAMILIES = {"A": 4, "AAAA": 6}
SCREEN_HOST = "vod-ap-aoc.tv.apple.com"
DEFAULT_CONTROLS = ("chongqing/udp/4", "hinet/udp/4")
_TOKEN = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}\Z")
_HOST = re.compile(r"(?=.{1,253}\Z)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+"
                   r"[a-zA-Z](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\Z")
_PROFILE = re.compile(r"[a-z0-9][a-z0-9-]{0,63}/(?:udp|tcp|doh|dot)/[46]\Z")
_CODECS = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9.,/_-]{0,191}\Z")


def token(value) -> bool:
    return isinstance(value, str) and bool(_TOKEN.fullmatch(value))


def hostname(value) -> bool:
    return isinstance(value, str) and bool(_HOST.fullmatch(value))


def profile_id(value) -> bool:
    return isinstance(value, str) and bool(_PROFILE.fullmatch(value))


def _valid_items(items, predicate) -> bool:
    return isinstance(items, tuple) and all(predicate(item) for item in items) and len(set(items)) == len(items)


def _integer(value, minimum, maximum) -> bool:
    return type(value) is int and minimum <= value <= maximum


def _number(value, minimum, maximum) -> bool:
    return type(value) in (int, float) and minimum <= value <= maximum and math.isfinite(value)


def candidate_order(items, order: str, seed: int, round_number: int, scope: str) -> list:
    if order == "random":
        # An explicitly encoded key gives Python and Kotlin the same sequence for the same input list.
        prefix = f"presto-v1\n{seed}\n{round_number}\n{scope}\n".encode()
        return [items[index] for index in sorted(range(len(items)),
                                                key=lambda index: sha256(prefix + str(index).encode()).digest())]
    return list(reversed(items)) if order == "alternating" and round_number % 2 == 0 else list(items)


@dataclass(frozen=True)
class Selection:
    programme_id: str | None = None
    preview_id: str | None = None
    stable_variant_id: str | None = None
    resolution: tuple[int, int] | None = None
    codecs: str | None = None
    video_range: str | None = None
    pathways: tuple[str, ...] = ()
    sequences: tuple[int, ...] = ()

    def __post_init__(self):
        if any(value is not None and not token(value)
               for value in (self.programme_id, self.preview_id, self.stable_variant_id)):
            raise PrestoError("Use catalogue and stable variant identifiers without URLs.")
        if self.preview_id and not self.programme_id:
            raise PrestoError("A fixed preview requires its programme ID.")
        if self.resolution is not None and (not isinstance(self.resolution, tuple) or len(self.resolution) != 2
                                            or any(not _integer(value, 1, 16384) for value in self.resolution)):
            raise PrestoError("Use a resolution such as 3840x1600.")
        if self.codecs is not None and (not isinstance(self.codecs, str) or not _CODECS.fullmatch(self.codecs)):
            raise PrestoError("Use a comma-separated list of HLS codec identifiers.")
        if self.video_range is not None and self.video_range not in ("SDR", "PQ", "HLG"):
            raise PrestoError("Use SDR, PQ or HLG for the video range.")
        if not _valid_items(self.pathways, PATHWAYS.__contains__):
            raise PrestoError("Choose distinct ap, fa or ak pathways.")
        if not _valid_items(self.sequences, lambda n: _integer(n, 0, 2**53 - 1)) or len(self.sequences) > 20:
            raise PrestoError("Choose at most twenty distinct non-negative media sequences.")


@dataclass(frozen=True)
class Group:
    id: str
    profiles: tuple[str, ...]

    def __post_init__(self):
        if not token(self.id) or not self.profiles or not _valid_items(self.profiles, profile_id):
            raise PrestoError("Use distinct resolver profiles in each named group.")


@dataclass(frozen=True)
class SteeringOptions:
    reloads: int = 0
    timeout_s: float = 8.0
    max_wait_s: float = 600.0
    pathway_hint: str | None = None
    throughput_bps: int | None = None
    only: bool = False

    def __post_init__(self):
        if not _integer(self.reloads, 0, 5) or not _number(self.timeout_s, 0.25, 30) or not _number(
                self.max_wait_s, 0, 1800) or type(self.only) is not bool:
            raise PrestoError("Invalid steering limits.")
        if self.throughput_bps is not None and not _integer(self.throughput_bps, 1, 2**53 - 1):
            raise PrestoError("Use a positive integer throughput hint in bit/s.")
        if self.pathway_hint is not None and self.pathway_hint not in PATHWAYS:
            raise PrestoError("Use ap, fa or ak for the steering pathway hint.")
        if not (self.only or self.reloads) and (self.pathway_hint is not None or self.throughput_bps is not None):
            raise PrestoError("Steering hints require an enabled steering probe.")


@dataclass(frozen=True)
class MeasurementPlan:
    groups: tuple[Group, ...]
    seed: int
    selection: Selection = field(default_factory=Selection)
    controls: tuple[str, ...] = ()
    mode: str = "standard"
    rounds: int = 1
    segments: int = 1
    families: tuple[int, ...] = (4, 6)
    record_types: tuple[str, ...] = ("A", "AAAA")
    order: str = "random"
    screen_hostname: str | None = None
    max_bytes: int = 256 * MIB
    max_requests: int = 180
    request_timeout_s: float = 15.0
    dns_timeout_s: float = 3.0
    max_segment_bytes: int = 24 * MIB
    quick_range_bytes: int | None = None
    pace_s: float = 0.25
    verify_hashes: bool = False
    steering: SteeringOptions = field(default_factory=SteeringOptions)
    external_attribution: bool = False

    def __post_init__(self):
        if (not isinstance(self.groups, tuple) or not 1 <= len(self.groups) <= 30 or
                not all(isinstance(group, Group) for group in self.groups) or
                len({group.id for group in self.groups}) != len(self.groups) or
                not _valid_items(self.controls, profile_id) or
                (len(self.groups) > 1 and not self.controls) or
                any(not set(self.controls).issubset(group.profiles) for group in self.groups)):
            raise PrestoError("Each named group must include the plan's fixed controls.")
        if self.mode not in ("quick", "standard") or self.order not in ("random", "listed", "alternating"):
            raise PrestoError("Invalid measurement mode or candidate order.")
        if not _valid_items(self.families, (4, 6).__contains__) or not self.families or any(
                type(family) is not int for family in self.families):
            raise PrestoError("Select IPv4, IPv6 or both CDN transfer families.")
        if not _valid_items(self.record_types, RECORD_FAMILIES.__contains__) or not self.record_types:
            raise PrestoError("Select A, AAAA or both DNS record types.")
        if not self.screen_hostname and not set(self.families).issubset(RECORD_FAMILIES[t] for t in self.record_types):
            raise PrestoError("Each CDN transfer family requires its matching DNS record type.")
        if self.screen_hostname is not None and not hostname(self.screen_hostname):
            raise PrestoError("Use a fully qualified DNS hostname for the screen.")
        integers = ((self.seed, 0, 2**32 - 1), (self.rounds, 1, 30), (self.segments, 1, 20),
                    (self.max_bytes, MIB, 4096 * MIB), (self.max_requests, 1, 5000),
                    (self.max_segment_bytes, MIB, 128 * MIB))
        numbers = ((self.request_timeout_s, 0.25, 120), (self.dns_timeout_s, 0.25, 30), (self.pace_s, 0, 10))
        if not all(_integer(*args) for args in integers) or not all(_number(*args) for args in numbers):
            raise PrestoError("Invalid measurement limits or seed.")
        if self.quick_range_bytes is not None and (self.mode != "quick" or not _integer(
                self.quick_range_bytes, 16_384, min(4 * MIB, self.max_segment_bytes))):
            raise PrestoError("The quick range must fit the per-segment payload limit.")
        if self.mode == "quick" and not self.screen_hostname and self.quick_range_bytes is None:
            raise PrestoError("An ordinary quick plan requires a byte-range size.")
        if len(self.selection.pathways) > 1 or self.verify_hashes:
            if self.mode != "standard" or self.screen_hostname or self.steering.only:
                raise PrestoError("Pathway comparison and object hashes require complete standard transfers.")
        if self.screen_hostname and (self.mode != "quick" or self.quick_range_bytes is not None or
                                     self.selection != Selection() or self.external_attribution or
                                     self.steering.only or self.steering.reloads):
            raise PrestoError("A DNS screen uses hostname and resolver settings only.")
        if type(self.verify_hashes) is not bool or type(self.external_attribution) is not bool:
            raise PrestoError("Invalid measurement plan flags.")

    def record(self) -> dict:
        return {"schema_version": 1, **asdict(self)}

    def write(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("x", encoding="utf-8") as output:
            json.dump(self.record(), output, indent=2, allow_nan=False)
            output.write("\n")

    @classmethod
    def read(cls, path: Path):
        try:
            with path.open(encoding="utf-8-sig") as source:
                text = source.read(MIB + 1)
            if len(text) > MIB:
                raise ValueError
            record = json.loads(text)
            version = record.pop("schema_version")
            if type(version) is not int or version != 1:
                raise ValueError
            if set(record) != {part.name for part in fields(cls)}:
                raise ValueError
            selected = _tuples(record.pop("selection"), "pathways", "sequences", "resolution")
            steering = SteeringOptions(**record.pop("steering"))
            groups = tuple(Group(**_tuples(group, "profiles")) for group in record.pop("groups"))
            return cls(groups, selection=Selection(**selected), steering=steering,
                       **_tuples(record, "controls", "families", "record_types"))
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            raise PrestoError("Choose a valid version 1 measurement plan.") from None


def _tuples(record: dict, *names: str) -> dict:
    for name in names:
        if name in record and record[name] is not None:
            if not isinstance(record[name], list):
                raise ValueError
            record[name] = tuple(record[name])
    return record
