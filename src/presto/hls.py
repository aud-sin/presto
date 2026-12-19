import base64
import binascii
import json
import random
import re
from dataclasses import dataclass
from importlib.resources import files
from urllib.parse import urlencode, urljoin, urlsplit

import m3u8

from presto.dns import Dns, Profile
from presto.http import Https
from presto.measurement import Selection, SteeringOptions, token
from presto.model import BudgetExhausted, ByteRange, PrestoError, https_url
from presto.steering import observe
from presto.windows import Interface

_CATALOGUE_HOST = "uts-api.itunes.apple.com"
# These public web-client parameters identify the catalogue request and carry no account credentials.
_CATALOGUE_QUERY = urlencode({
    "caller": "web", "pfm": "web", "locale": "en-US", "sf": "143441", "v": "100",
    "utscf": "OjAAAAAAAAA~", "utsk": "6e3013c6d6fae3c2::::::235656c069bb0efb",
})
_SUPPLEMENTAL = re.compile(r'(?:^|,)SUPPLEMENTAL-CODECS="([^"]*)"')
_PLAYLIST_LIMIT = 1_500_000


@dataclass(frozen=True)
class Variant:
    url: str
    pathway_id: str | None = None
    stable_id: str | None = None
    resolution: tuple[int, int] | None = None
    codecs: str | None = None
    supplemental_codecs: str | None = None
    video_range: str | None = None
    average_bps: int | None = None
    peak_bps: int | None = None
    fps: float | None = None

    @property
    def hostname(self) -> str:
        return urlsplit(self.url).hostname

    @property
    def quality(self) -> str:
        base = set(re.split(r"[, ]+", self.codecs or ""))
        enhanced = set(re.split(r"[, ]+", self.supplemental_codecs or ""))
        dolby_vision = any(codec.startswith(("dvh1.", "dvhe.")) for codec in base | enhanced)
        if self.resolution and self.resolution[0] >= 3840:
            if dolby_vision:
                return "4K HEVC Dolby Vision"
            if any(codec.startswith(("hvc1.", "hev1.")) for codec in base):
                return "4K HEVC"
            return "4K"
        return "Video" if self.resolution else "Unspecified media"

    def public_record(self) -> dict:
        return {"hostname": self.hostname, "pathway_id": self.pathway_id, "stable_variant_id": self.stable_id,
                "resolution": self.resolution, "codecs": self.codecs, "supplemental_codecs": self.supplemental_codecs,
                "video_range": self.video_range, "average_bandwidth_bps": self.average_bps,
                "peak_bandwidth_bps": self.peak_bps, "frame_rate": self.fps, "selection": self.quality}


@dataclass(frozen=True)
class Initialisation:
    url: str
    span: ByteRange | None = None


@dataclass(frozen=True)
class Segment:
    sequence: int
    duration: float
    url: str
    span: ByteRange | None = None
    pathway_id: str | None = None
    start_s: float = 0.0
    discontinuity_sequence: int = 0
    discontinuity: bool = False
    gap: bool = False
    initialisation: Initialisation | None = None
    program_date_time: str | None = None

    @property
    def hostname(self) -> str:
        return urlsplit(self.url).hostname

    def request_range(self, quick_bytes: int | None) -> ByteRange | None:
        if quick_bytes is None:
            return self.span
        if self.span:
            return ByteRange(self.span.start, min(self.span.length, quick_bytes))
        return ByteRange(0, quick_bytes)


@dataclass(frozen=True)
class Trailer:
    programme: str
    preview: str
    catalogue_id: str | None
    preview_id: str | None
    variant: Variant
    variants: tuple[Variant, ...]
    steering: dict | None
    segments: tuple[Segment, ...]
    paired_variants: tuple[Variant, ...] = ()
    steering_observation: dict | None = None

    def public_record(self) -> dict:
        groups: dict[tuple, list[Variant]] = {}
        for variant in self.variants:
            groups.setdefault((variant.pathway_id, variant.hostname), []).append(variant)
        return {
            "programme": self.programme, "preview": self.preview, "catalogue_id": self.catalogue_id,
            "preview_id": self.preview_id, "variant": self.variant.public_record(), "content_steering": self.steering,
            "pathways": [{"pathway_id": pathway, "hostname": host, "variant_count": len(variants),
                          "matching_stable_variant": (any(v.stable_id == self.variant.stable_id for v in variants)
                                                      if self.variant.stable_id else None)}
                         for (pathway, host), variants in groups.items()],
            "variant_count": len(self.variants),
            "paired_variants": [variant.public_record() for variant in self.paired_variants],
            "steering_observation": self.steering_observation,
        }


def _playlist(text: str, source_url: str):
    if not text.startswith("#EXTM3U"):
        raise PrestoError("The response is not an HLS playlist.")
    try:
        return m3u8.loads(text, uri=source_url)
    except (ValueError, TypeError, KeyError, IndexError, AttributeError):
        raise PrestoError("The HLS playlist could not be parsed.") from None


def _absolute(base: str, relative: str) -> str:
    url = urljoin(base, relative)
    if "{$" in url:
        raise PrestoError("The playlist uses unsupported HLS URI variable substitution.")
    https_url(url)
    return url


def _master(text: str, source_url: str):
    playlist = _playlist(text, source_url)
    if any(key.method and key.method != "NONE" for key in playlist.session_keys):
        raise PrestoError("The HLS master declares encrypted media.")
    if not playlist.is_variant:
        return (), None
    lines = [line.partition(":")[2] for line in text.splitlines() if line.startswith("#EXT-X-STREAM-INF:")]
    if len(lines) != len(playlist.playlists):
        raise PrestoError("The HLS master contains inconsistent variant records.")
    variants = []
    for variant, line in zip(playlist.playlists, lines):
        info = variant.stream_info
        if not info.resolution:
            continue
        supplemental = _SUPPLEMENTAL.search(line)
        codec_pattern = r"[A-Za-z0-9.,/_ -]{1,256}"
        codecs = info.codecs if info.codecs and re.fullmatch(codec_pattern, info.codecs) else None
        enhanced = supplemental[1] if supplemental and re.fullmatch(codec_pattern, supplemental[1]) else None
        variants.append(Variant(_absolute(source_url, variant.uri), info.pathway_id if token(info.pathway_id) else None,
                                info.stable_variant_id if token(info.stable_variant_id) else None,
                                info.resolution, codecs, enhanced,
                                info.video_range if info.video_range in ("SDR", "PQ", "HLG") else None,
                                info.average_bandwidth, info.bandwidth, info.frame_rate))
    if not variants:
        raise PrestoError("The HLS master does not contain a regular video variant with a resolution.")
    return tuple(variants), playlist.content_steering


def master(text: str, source_url: str) -> tuple[tuple[Variant, ...], dict | None]:
    variants, tag = _master(text, source_url)
    return variants, steering_info(tag, source_url)


def steering_info(steering, source_url: str | None = None) -> dict | None:
    if steering is None:
        return None
    embedded = steering.uri.startswith("data:")
    result = {"initial_pathway_id": steering.pathway_id if token(steering.pathway_id) else None, "embedded": embedded,
              "server_hostname": None if embedded else urlsplit(steering.absolute_uri).hostname}
    if embedded:
        try:
            data = json.loads(base64.b64decode(steering.uri.partition(",")[2], validate=True))
            priority = data.get("PATHWAY-PRIORITY")
            version, ttl = data.get("VERSION"), data.get("TTL")
            result.update({"version": version if type(version) is int else None,
                           "ttl": ttl if type(ttl) in (int, float) and 0 <= ttl < float("inf") else None,
                           "pathway_priority": priority if isinstance(priority, list) and all(map(token, priority))
                           else None, "reload_hostname": urlsplit(urljoin(source_url or "", data.get("RELOAD-URI")
                                                                           or "")).hostname
                           if data.get("RELOAD-URI") else None})
        except (ValueError, TypeError, AttributeError, binascii.Error):
            result["embedded_parse_error"] = True
    return result


def _codec_set(value: str | None) -> frozenset[str]:
    return frozenset(item.strip() for item in (value or "").split(",") if item.strip())


def select_variant(variants: tuple[Variant, ...], selection: Selection = Selection()) -> Variant:
    eligible = [v for v in variants if (not selection.stable_variant_id or v.stable_id == selection.stable_variant_id)
                and (not selection.resolution or v.resolution == selection.resolution)
                and (not selection.video_range or v.video_range == selection.video_range)
                and _codec_set(selection.codecs) <= _codec_set(v.codecs) | _codec_set(v.supplemental_codecs)]
    if selection.pathways:
        eligible = [v for v in eligible if v.pathway_id == selection.pathways[0]]
    else:
        eligible = ([v for v in eligible if v.pathway_id == "ap"] or
                    [v for v in eligible if v.pathway_id is None] or eligible)
    if not eligible:
        raise PrestoError("No video variant matches the requested pathway and rendition attributes.")
    priority = {"4K HEVC Dolby Vision": 3, "4K HEVC": 2, "4K": 1, "Video": 0}
    return max(eligible, key=lambda v: (priority[v.quality], v.average_bps or v.peak_bps or 0, v.peak_bps or 0))


def _rendition(variant: Variant) -> tuple:
    return (variant.stable_id, variant.resolution, _codec_set(variant.codecs), _codec_set(variant.supplemental_codecs),
            variant.video_range, variant.peak_bps, variant.fps)


def pair_variants(variants: tuple[Variant, ...], preferred: Variant, pathways: tuple[str, ...]) -> tuple[Variant, ...]:
    if len(pathways) <= 1:
        return (preferred,)
    if not preferred.stable_id:
        raise PrestoError("Pathway pairing requires a stable variant ID.")
    result = []
    for pathway in pathways:
        matches = {v.url: v for v in variants if v.pathway_id == pathway and _rendition(v) == _rendition(preferred)
                   and ((v.average_bps is None and preferred.average_bps is None) or
                        (v.average_bps is not None and preferred.average_bps is not None and
                         abs(v.average_bps - preferred.average_bps) <= 2))}
        if len(matches) != 1:
            raise PrestoError(f"Pathway {pathway} has no unambiguous matching stable video rendition.")
        result.append(next(iter(matches.values())))
    return tuple(result)


def _span(value: str | None, url: str, previous: Segment | Initialisation | None) -> ByteRange | None:
    if not value:
        return None
    length, delimiter, offset = value.partition("@")
    try:
        start = int(offset) if delimiter else previous.span.end + 1
        if not delimiter and previous.url != url:
            raise ValueError
        span = ByteRange(start, int(length))
        if start < 0 or span.length <= 0:
            raise ValueError
        return span
    except (AttributeError, ValueError):
        raise PrestoError("The media playlist contains an invalid implicit or explicit byte range.") from None


def media_timeline(text: str, source_url: str, pathway_id: str | None = None) -> tuple[Segment, ...]:
    playlist = _playlist(text, source_url)
    if playlist.is_variant or playlist.is_i_frames_only or not playlist.is_endlist:
        raise PrestoError("Expected a complete, on-demand HLS video media playlist.")
    if any(key and key.method and key.method != "NONE" for key in playlist.keys):
        raise PrestoError("The media playlist declares encrypted segments.")
    initialisations, previous_map = {}, None
    for entry in playlist.data.get("segment_map", []):
        url = _absolute(source_url, entry["uri"])
        previous_map = Initialisation(url, _span(entry.get("byterange"), url, previous_map))
        initialisations[id(entry)] = previous_map
    segments, start = [], 0.0
    sequence = playlist.media_sequence or 0
    discontinuity = playlist.discontinuity_sequence or 0
    if sequence < 0 or discontinuity < 0:
        raise PrestoError("The media playlist has an invalid sequence number.")
    for offset, item in enumerate(playlist.segments):
        if not 0 < item.duration < float("inf"):
            raise PrestoError("The media playlist contains an invalid segment duration.")
        url = _absolute(source_url, item.uri)
        span = _span(item.byterange, url, segments[-1] if segments else None)
        discontinuity += bool(item.discontinuity)
        mapped = playlist.data["segments"][offset].get("init_section")
        dated = item.current_program_date_time
        segments.append(Segment(sequence + offset, item.duration, url, span, pathway_id, start, discontinuity,
                                bool(item.discontinuity), bool(item.gap_tag), initialisations.get(id(mapped)),
                                dated.isoformat() if dated else None))
        start += item.duration
    if not segments:
        raise PrestoError("The media playlist contains no video segments.")
    return tuple(segments)


def media(text: str, source_url: str) -> tuple[Segment | None, ...]:
    return tuple(None if segment.gap else segment for segment in media_timeline(text, source_url))


def pair_timelines(timelines: tuple[tuple[Segment, ...], ...]) -> None:
    def identity(row):
        return (row.sequence, row.start_s, row.duration, row.discontinuity_sequence, row.discontinuity,
                row.gap, row.program_date_time, row.span,
                (row.initialisation.span,) if row.initialisation else None)

    first = tuple(map(identity, timelines[0]))
    if any(tuple(map(identity, rows)) != first for rows in timelines[1:]):
        raise PrestoError("The pathway media sequences, timelines or byte-range semantics differ.")


def select_segments(timelines: tuple[tuple[Segment, ...], ...], count: int, selection: Selection,
                    rng: random.Random) -> tuple[Segment, ...]:
    pair_timelines(timelines)
    first = {row.sequence: row for row in timelines[0] if not row.gap}
    if selection.sequences:
        if any(sequence not in first for sequence in selection.sequences):
            raise PrestoError("A fixed media sequence is missing or marked as a gap.")
        sequences = selection.sequences
    else:
        sequences = tuple(row.sequence for row in sample(tuple(None if row.gap else row for row in timelines[0]),
                                                          count, rng))
    by_pathway = [{row.sequence: row for row in rows} for rows in timelines]
    return tuple(rows[sequence] for sequence in sequences for rows in by_pathway)


def sample(segments: tuple[Segment | None, ...], count: int, rng: random.Random) -> tuple[Segment, ...]:
    windows = [segments[start:start + count] for start in range(len(segments) - count + 1)
               if all(segments[start:start + count])]
    if not windows:
        raise PrestoError("The trailer has too few consecutive usable segments for this run.")
    return rng.choice(windows)


def previews(data: dict, catalogue_id: str) -> list[tuple[str, str, str]]:
    result = []
    for shelf in data.get("data", {}).get("canvas", {}).get("shelves", []):
        if shelf.get("id") != f"uts.col.Trailers.{catalogue_id}":
            continue
        for item in shelf.get("items", []):
            if item.get("type") != "Preview" or item.get("targetType") != "Show":
                continue
            for playable in item.get("playables", []):
                url = playable.get("assets", {}).get("hlsUrl")
                if isinstance(url, str) and urlsplit(url).hostname == "play-edge.itunes.apple.com":
                    title = item.get("title")
                    title = title if isinstance(title, str) and "://" not in title and "?" not in title else None
                    identity = item.get("id")
                    result.append((title or "Public trailer", identity if token(identity) else None, url))
    return list(dict.fromkeys(result))


class Discovery:
    def __init__(self, http: Https, dns: Dns, interface: Interface, candidates: list[Profile], rng: random.Random):
        self.http, self.dns, self.interface, self.candidates, self.rng = http, dns, interface, candidates, rng
        self.http_log: list[dict] = []
        self.dns_log = []
        self.issues: list[str] = []
        self.programmes = json.loads(files("presto").joinpath("data", "programmes.json").read_text(encoding="utf-8"))
        self.remaining = []

    def _get(self, url: str, name: str, headers: dict | None = None, peer: str | None = None):
        for _ in range(4):
            result, body, location = self.http.request(url, name, _PLAYLIST_LIMIT, keep_body=True,
                                                       interface=self.interface if peer else None,
                                                       peer=peer, headers=headers)
            self.http_log.append(result.record() | {"kind": name})
            if result.status == "interrupted":
                raise KeyboardInterrupt
            if result.status == "complete":
                try:
                    return body.decode("utf-8-sig"), url
                except UnicodeError:
                    raise PrestoError("The metadata response is not UTF-8 text.") from None
            if not peer and result.http_status in {301, 302, 303, 307, 308} and location:
                url = _absolute(url, location)
                continue
            raise PrestoError(f"{name.replace('_', ' ').capitalize()} failed on {result.hostname} ({result.status}).")
        raise PrestoError("The metadata redirect limit was reached.")

    def _media(self, url: str, record_types: tuple[str, ...]):
        try:
            return self._get(url, "media_playlist")
        except BudgetExhausted:
            raise
        except PrestoError as original:
            host = https_url(url).hostname
            for profile in self.candidates[:2]:
                for record_type in record_types:
                    family = 4 if record_type == "A" else 6
                    if not self.interface.supports(family):
                        continue
                    lookup = self.dns.lookup(host, record_type, profile, self.interface)
                    self.dns_log.append(lookup)
                    if lookup.status == "interrupted":
                        raise KeyboardInterrupt
                    for peer in lookup.addresses[:1]:
                        try:
                            return self._get(url, "media_playlist", peer=peer)
                        except BudgetExhausted:
                            raise
                        except PrestoError:
                            continue
            raise original

    def _trailer(self, url: str, programme: str, preview: str, catalogue_id: str | None,
                 preview_id: str | None, count: int, selection: Selection, steering_options: SteeringOptions,
                 record_types: tuple[str, ...]) -> Trailer:
        text, effective = self._get(url, "master_playlist")
        variants, tag = _master(text, effective)
        steering = steering_info(tag, effective)
        observation = (observe(tag, effective, self.http, steering_options)
                       if steering_options.only or steering_options.reloads else None)
        if variants:
            chosen = select_variant(variants, selection)
            paired = pair_variants(variants, chosen, selection.pathways)
            if steering_options.only or (observation and observation["stop_reason"] == "interrupted"):
                return Trailer(programme, preview, catalogue_id, preview_id, chosen, variants, steering, (),
                               paired, observation)
            timelines = []
            for variant in paired:
                playlist, media_url = self._media(variant.url, record_types)
                timelines.append(media_timeline(playlist, media_url, variant.pathway_id))
        else:
            chosen = Variant(effective)
            paired = (chosen,)
            if selection != Selection(sequences=selection.sequences):
                raise PrestoError("A fixed video rendition requires a multivariant playlist.")
            if steering_options.only:
                return Trailer(programme, preview, catalogue_id, preview_id, chosen, variants, steering, (),
                               paired, observation)
            timelines = [media_timeline(text, effective)]
        segments = select_segments(tuple(timelines), count, selection, self.rng)
        return Trailer(programme, preview, catalogue_id, preview_id, chosen, variants, steering, segments,
                       paired, observation)

    def _catalogue(self, identifier: str):
        url = f"https://{_CATALOGUE_HOST}/uts/v3/shows/{identifier}?{_CATALOGUE_QUERY}"
        text, _ = self._get(url, "catalogue", {"Origin": "https://tv.apple.com"})
        options = previews(json.loads(text), identifier)
        if not options:
            raise PrestoError("No public trailer was found in the catalogue response.")
        return options

    def choose(self, manual: str | None, count: int, *, selection: Selection = Selection(),
               steering: SteeringOptions = SteeringOptions(), record_types=("A", "AAAA")) -> Trailer:
        criteria = (count, selection, steering, record_types)
        if manual:
            return self._trailer(manual, "User-supplied HLS", "Public media", None, None, *criteria)
        if selection.programme_id:
            identifier = selection.programme_id
            programme = next((p["title"] for p in self.programmes if p["id"] == identifier), identifier)
            try:
                options = self._catalogue(identifier)
            except (ValueError, TypeError, AttributeError):
                raise PrestoError("The fixed programme returned an unexpected trailer catalogue.") from None
            if selection.preview_id:
                selected = [option for option in options if option[1] == selection.preview_id]
                if len(selected) != 1:
                    raise PrestoError("The fixed public preview is unavailable or ambiguous.")
                title, preview_id, url = selected[0]
                return self._trailer(url, programme, title, identifier, preview_id, *criteria)
            for title, preview_id, url in self.rng.sample(options, len(options)):
                try:
                    return self._trailer(url, programme, title, identifier, preview_id, *criteria)
                except BudgetExhausted:
                    raise
                except PrestoError as error:
                    self.issues.append(f"{programme}: {error}")
            raise PrestoError("No available preview in the fixed programme matches the requested experiment.")
        for _ in range(len(self.programmes)):
            if not self.remaining:
                self.remaining = self.rng.sample(self.programmes, len(self.programmes))
            show = self.remaining.pop()
            try:
                options = self._catalogue(show["id"])
                title, preview_id, url = self.rng.choice(options)
                return self._trailer(url, show["title"], title, show["id"], preview_id, *criteria)
            except BudgetExhausted:
                raise
            except (ValueError, TypeError, AttributeError):
                self.issues.append(f"{show['title']}: unexpected catalogue response.")
            except PrestoError as error:
                self.issues.append(f"{show['title']}: {error}")
        raise PrestoError("Automatic discovery could not load a public trailer. You can supply a public HLS URL.")
