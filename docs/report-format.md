# Presto measurement formats

Presto v0.2.0 uses unsigned measurement plan schema 1, benchmark report schema
3 and local comparison summary schema 1. Each has its own version number.
UTF-8 JSON is the canonical interchange format. CSV is a view of report rows
with nested data in `details_json`. Store machine-specific evidence under
`results/` and review local addresses, adapter names, cache labels and times
before sharing results.

## Measurement plan schema 1

`presto plan --save-plan FILE` builds a plan without accessing the network.
`presto benchmark --plan FILE` resolves profile IDs against the bundled
catalogue and fetches current manifests. An explicit programme, preview,
rendition constraint or sequence is validated against the current input.
An unavailable fixed selection produces an explicit round error.

| Field | Meaning |
| --- | --- |
| `selection` | Programme, preview and stable video IDs, optional resolution, codecs and dynamic range, ordered pathways, and exact sequences. Null selectors are unconstrained. An empty sequence list uses the sampled count. |
| `groups`, `controls` | Ordered named groups of exact `resolver/transport/endpoint-family` profile IDs. Each group includes every named control. |
| `record_types`, `families` | Ordered DNS record types and CDN transfer families. They are independent of DNS endpoint family. |
| `seed`, `rounds`, `order` | Replay parameters for selection and scheduling. `listed` preserves planner order and `alternating` reverses that order on even rounds. |
| `mode`, `segments`, `screen_hostname` | Quick range, standard complete object or DNS screen scope. Each screen targets one hostname. |
| Limits, `verify_hashes`, `steering`, `external_attribution` | Application byte, request, object and pacing limits, selected research features and steering hints. |

The plan contains no URLs, source addresses, TLS secrets, ledger location or
cache contents. Select the interface, local export paths, ledger and cache
location at execution time. Automatic discovery is reproducible for a fixed
catalogue order and Python implementation. Explicit identifiers and sequences
give a stronger cross-platform contract when the catalogue changes.

For `random` candidate execution order, compute SHA-256 over the UTF-8 bytes
of `presto-v1\nSEED\nROUND\nSCOPE\nINDEX`, replacing `\n` with LF. Sort the
zero-based input indices by unsigned digest bytes. DNS scope is
`dns|GROUP|HOST`. Media scope is `media|GROUP|FAMILY|IS_INIT|SEQUENCE`.
`IS_INIT` is 1 for initialisation-only jobs and 0 for jobs that include video.
`SEQUENCE` is 0 for the initialisation-only schedule. The input order comes
from the plan's resolver order, ascending numeric addresses within each
DNS answer, and the selected sequence and pathway order. [Shared test vectors](../tests/fixtures/v020-contract.json)

## Benchmark report schema 3

The report records local adapter and socket observations separately from
`upstream_path`. All times describe the measuring host or the remote response.
Transfer timings and `EXTINF` are seconds, DNS timings are milliseconds,
sizes are bytes and advertised bandwidth is bit/s. Goodput values are SI Mbps.
`null` represents unknown or unavailable values. Transfer `address` identifies
the requested peer. Attribution `edge_ip` is populated from the verified
connected socket.

| JSON location | Evidence |
| --- | --- |
| `measurement_plan`, `settings` | Unsigned plan and effective run settings. Manual URL runs retain realised assets and settings and omit the replay plan. |
| `rounds[].asset`, `selected_segments` | Public preview and variant identity, pathway and CDN hostname, media sequence, timeline and discontinuity, range, and separate initialisation metadata. |
| `rounds[].dns`, `dns_summary` | Per-query outcome, attempted transports, TCP fallback causes, CNAME and TTL records, and shared or changed usable address sets. |
| `rounds[].admission` | Per-family remaining and required HTTP body bytes and request attempts, planned jobs in execution order, and admission or deferral outcome. |
| `rounds[].samples` | Pinned requests with route, HTTP status, cache headers, byte count, timings and hashes for complete objects. Two resolver profiles can share one physical job. |
| `rounds[].equivalence` | Per family, sequence and role. States are `manifest_paired`, `partially_verified`, `byte_equivalent`, `different_bytes`, `verified_object` for a single pathway, or `not_declared` for an absent map. A manifest mismatch is a round error. |
| `rounds[].samples[].attribution` | An entry per applicable pathway with `pathway_id`, `cdn_hostname`, `edge_ip`, `network_prefix`, `origin_asn`, `network_operator`, `cdn_provider`, `attribution_evidence`, `attribution_confidence` and `observation_timestamp`. |
| `rounds[].asset.steering_observation` | Initial pathway, version, priority, TTL, request time, reload hostname, optional hints and stop reason. URLs and response parameters stay in memory. |
| `group_rankings`, `pathway_rankings` | Family-specific resolver rankings by group and family-specific pathway rankings when the hash gate passed. `rankings` mirrors the sole group for single-group consumers. |
| `budget`, `interrupted` | This invocation's application body and attempt counts, optional ledger balances, and graceful interruption evidence. |

Attribution confidence can be `unknown`, `low`, `medium`, `high` or
`conflicting`. A missing provider is `null`. Route labels such as cache names
give HTTP evidence and leave physical edge location unverified. Optional
RIPEstat origin queries use the verified public edge address and its ASN.
The query parameters omit locally observed source addresses and adapter
details. A provider can still see the connection's normal Internet egress
address. Network origin results carry a source and timestamp and are cached
locally for up to one day. [RIPEstat Network Info](https://stat.ripe.net/docs/data-api/api-endpoints/network-info)

## Shared budget ledger

The SQLite ledger has its own schema 1 and stores limits plus application
attempt charges. Its adjacent lock database serialises active commands using
the same ledger. Keep the local file family together while in use. A DNS
wire attempt costs one request and zero HTTP bytes. A DoH, metadata, steering,
attribution or pinned media attempt reserves its maximum readable body
before opening a socket. A graceful outcome settles actual bytes, including
partial reads. An unsettled reservation after forced process termination
remains visible as uncertain and still reduces the remaining allowance.

The ledger measures application HTTP bodies and attempts. TLS, retransmissions,
underlying system resolver traffic and read-ahead bytes fall outside its counter.
Android counts each explicit Current network DNS platform call as one application
attempt with zero HTTP response-body bytes. The
JSON plan and report accounting fields are the portable interface. Kotlin can
implement equivalent atomic reservation and settlement using its own SQLite
layer or other durable storage.

## Legacy reports and multi-window summaries

`summarise` imports v0.1.0 schema 1, v0.1.1 schema 2 and v0.2.0 schema 3
benchmark JSON. It preserves the source windows and displayed ranks. A legacy
record missing an on-time metric stays unknown. It never upgrades legacy
throughput, infers missing controls or re-ranks those bytes under v0.2.0.
`--from-screen` also accepts the schema 2 shortlist and re-resolves the
chosen catalogue profiles. CSV remains an export format.

Cross-window summary pairs require separate input reports, a matching
transfer family, standard mode, matching observed identities and transfer
limits, and at least one shared designated control with an on-time result.
The two original default controls are recognised for legacy reports where
they are present. New summary identities include ranges, timeline and
initialisation metadata when available. A missing or different identity
keeps a window visible independently. Matched windows report each profile's
on-time difference from the common controls in that window. The format does
not combine raw goodput values. [Benchmark method](benchmark-method.md)

## Android TV exports

The full technical report is the existing portable Schema 3 object for Android's
single-pathway IPv4 and IPv6 Standard and Quick runs. The private history wrapper
stores the report and original Ordinary retest configuration together. The configuration
snapshot stays private for both export choices. Full export requires confirmation
each time and rejects reports containing request URLs or credential material.
The report adds `platform: "android"`, `settings.run_timeout_s` and optional
`interruption` details alongside the portable fields. From Phase 4.4b,
`settings.execution_policy` is `ordinary` or `controlled`. Socket records refer to
local Android binding evidence. Windows interface indices are unknown and
`upstream_path` stays `"unverified"`. Transfer records can report
`headers_s`, `first_body_s` and `payload_mbps_after_headers`. Exact
`ttfb_s` and Windows `payload_mbps` remain null.

Ordinary execution uses Standard measurement semantics. Its `settings.max_bytes`,
`settings.max_requests`, `settings.run_timeout_s` and corresponding total limits
in `budget` are null. The `budget` object retains actual body bytes and application
attempt counts, with no `shared` entry. Family admission records retain the
scheduled jobs and family status. The required and available aggregate amounts
are null. Per-attempt timeouts and the media-object size guard remain numeric.
The `measurement_plan` field is null because schema 1 supports only compatible
Controlled configurations. Controlled reports retain their existing aggregate
limits, admission and ledger evidence.

Android resolves programme IDs in schema 1 plans against its bundled catalogue,
including any executable Legacy entries. An unavailable programme blocks plan
execution. Ordinary History retests require an Active programme or Automatic
in the original private configuration. Localised display names in the app use
the current catalogue. The recorded `asset.programme`, `catalogue_id`, preview
name and ID retain their report meanings.

Windows `summarise` reads both execution policies and historical reports,
preserving source ranks and unknown metrics. Ordinary Android windows have
no designated controls and remain independently visible. Paired comparisons
retain the existing identity, transfer-limit and common-control rules.

Android exports the observed initialisation identity when declared by the
playlist. The current single-pathway run collects video samples and
leaves hash, equivalence and attribution evidence unset or empty. Android
records the executed schema 1 plan and reports balances in `budget.shared`
when a ledger is selected. The Android SQLite database is an application
storage format. Standard windows with a complete portable media identity and limits
can be read by `summarise`. Quick, budget-deferred and interrupted fixture
windows are also readable and retain the applicable null ranking fields.
[Android storage and export](../android/README.md#rankings-and-json-reports)

Current network DNS uses `current-network-dns` as the selection ID in
`resolver_profiles`, DNS summaries, samples and rankings. Its profile record
has null transport, address and endpoint fields. The selected Android network
is available in `network.android_selected_network` and the lookup route.
The usable address strings identify their IP families. An untyped legacy
lookup has a null `record_type`; typed platform calls carry A or AAAA.
The attempt record includes application elapsed time and start time when
submitted. A skipped call leaves those fields null. DNS socket fields,
transport and TLS are unknown, and the wire records list is empty.
A DNS response code is retained only when Android provides one.
The `dns_platform` request counter counts submissions, including
a single legacy call returning both families. Windows `summarise --json`
retains the source ranks and available summary metrics for both dynamic and
catalogue selections in each window. A dynamic policy can resolve through
different services in different windows. Only catalogue profiles contribute
to cross-window comparisons and common controls. A schema 1 measurement plan cannot represent the
dynamic choice, so reports of these runs have a null `measurement_plan`.
[Platform DNS behaviour](../android/README.md#current-network-dns-phase-44a)

### Android Hybrid Bootstrap evidence

Schema 3 may include `dns_catalogue_revision` independently of the app
version. Catalogue profile records preserve `id`, `resolver`, `transport`,
`address` and `endpoint`, and may include `endpoint_family`, `port`,
`bootstrap_strategy` and `tls_hostname`. The configured `address` is numeric
for traditional or Static profiles and null for Dynamic profiles. The DoH
endpoint is the public lookup URL and the DoT endpoint is the TLS hostname.

Each Dynamic lookup can include `bootstrap` with `hostname`, `outcome`,
`selected_address`, `duration_ms`, `started_utc`, `request_attempts` and a
failure `detail`. A `cache_hit` retains the selected address and reports
zero new attempts and null timing. The lookup's `elapsed_ms` describes
the target DNS lookup only and is null when the target was never attempted.
The target attempt route records the selected numeric destination as
`target_ip` and an observed peer as `peer_ip` when available. Platform wire
attempts, wire RTT, recursive identity and upstream route remain unknown.
Submitted Bootstrap attempts count under `budget.requests.dns_bootstrap`.

Reports saved before these fields were introduced remain readable. Schema 1
plans continue to carry stable profile IDs and contain no resolved Bootstrap
address or cache. Windows can read report summaries with the optional fields.
Execution in each client depends on its own catalogue and compatible settings.

### Android redacted diagnostic reports

The default Android export is a separate JSON format with these identifiers.

```json
{
  "report_type": "presto-redacted",
  "schema_version": 1,
  "source_schema_version": 3,
  "platform": "android"
}
```

This format is independent of both the portable Schema 3 report and the portable
Schema 1 measurement plan. Windows report tools consume the full technical report.
The projection starts with an empty object at each level and emits the approved
fields and values. Unsupported source versions and conversion errors fail the export.

- Benchmark settings, timestamps including recorded offsets, public media identity,
  timeline, byte ranges and initialisation identity retain the recorded values.
  Transfers retain HTTP and TLS evidence, timing, byte counts, completion and
  after-headers goodput. Exact `ttfb_s` and Windows `payload_mbps` stay null when
  unknown. Cache evidence uses `cache.age_s`, `cache.hits`, `cache.x_cache` and
  `cache.cf_cache_status` when recognised.
- DNS profiles, transports, answer types, TTL, statuses, timings, and target
  and peer addresses retain their field-level meaning. New reports can include
  `network.configured_dns` from the selected Android network at run start.
  Older reports lack this observation. Scoped IPv6 DNS addresses keep the numeric
  address and omit the interface scope. Configured DNS addresses and observed
  socket peers do not establish which recursive server handled a platform lookup.
- Hybrid Bootstrap evidence retains the bundled hostname, outcome, public
  selected address, timing and application attempt count. Free-text Bootstrap
  errors become structured reason codes.
- Known public Apple/CDN hostnames and bundled DoH/DoT hostnames use an exact allowlist.
  Other hostnames receive report-local `hostname-N` aliases. Public CDN IPv4 and
  IPv6 addresses retain their original values. Anomalous CDN addresses use an
  object with `kind`, report-local `id` and `family` where known.
- Custom group IDs receive report-local `group-N` aliases across plan groups,
  rounds, DNS summaries and ranking keys. Controls remain linked by profile ID.
  Ranks, provisional flags, statistics, partial samples, budget counts and
  admissions retain their original values. Free-text errors become structured
  reason codes.
- Network transport and local binding verification remain visible. The projection
  omits local source addresses and ports, network handles, gateway and interface
  identifiers, custom Private DNS names, raw headers and unrecognised fields.
  Upstream routing remains unverified.
