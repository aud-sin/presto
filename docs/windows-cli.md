# Presto for Windows

Presto v0.2.1, building on the v0.2.0 CDN Intelligence Update, is a Windows Python CLI for DNS benchmarking and public Apple TV trailer delivery diagnostics. It supports reproducible measurement plans, shared budgets, HLS pathway comparisons, CDN attribution and limited Content Steering observations. It runs without an Apple device or account. [Changelog](changelog.md)

## Quick start on Windows

Install [uv](https://docs.astral.sh/uv/getting-started/installation/), then run the following commands in PowerShell from the checkout.

```powershell
uv sync --locked
uv run --locked presto doctor
uv run --locked presto resolvers
uv run --locked presto benchmark --mode quick
```

`doctor` lists active physical adapters and looks for virtual catch-all routes and explicit proxy settings. The benchmark verifies local socket evidence and keeps the upstream path labelled unverified. `--interface` accepts the adapter name or index shown by `doctor`. Clash Verge can stay enabled.

```powershell
uv run --locked presto benchmark --mode standard `
  --resolver chongqing --resolver hinet --family ipv4 `
  --max-mib 256 --max-requests 120 --timeout 15 --dns-timeout 3

uv run --locked presto benchmark --resolver google --resolver alidns `
  --transport doh --transport dot --family both --resolver-family ipv4

$publicHls = 'https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/main.m3u8'
uv run --locked presto benchmark --hls $publicHls --mode quick `
  --json results/example.presto.json --csv results/example.presto.csv
```

The developer example uses a separate delivery hostname from Apple Originals catalogue trailers. For a URL containing a signature, `--hls-file` reads one line from a local `.url` file and keeps the URL out of the process arguments. Supply only public HTTPS media. `--help` lists all options. Use `uv run --locked python -m presto` if a script entry point is unavailable.

## Measurement modes

| Mode | Defaults | Purpose |
| --- | --- | --- |
| `quick` | One round, one 512 KiB range, 12 MiB HTTP payload cap, 45 requests and 8 s HTTPS deadline | Check discovery, DNS and download connectivity. Range results are provisional and leave sustained throughput and real-time delivery unknown. |
| `quick --all-resolvers` | One DNS-only round, at most 96 application requests, 3 s per DNS attempt | Screen the whole catalogue on the known `ap` CDN hostname. Report every outcome and export the DNS profiles with usable answers. |
| `standard` | Three rounds, two consecutive complete segments, 256 MiB HTTP payload cap, 180 requests and 15 s HTTPS deadline | Compare complete segments and on-time delivery across rounds. |

Without a screen or explicit selection, the two benchmark modes compare Chongqing Telecom and Chunghwa Telecom. Defaults include serial transfers, a 3 s DNS timeout, a 24 MiB object cap and a 0.25 s delay between DNS or segment probes. Use `--rounds`, `--segments`, `--max-mib`, `--max-requests`, `--timeout`, `--segment-mib`, `--range-kib` and `--pace` to change the workload. The payload cap covers consumed application HTTP response bodies, including metadata and DoH. DNS wire bytes, packet overhead and socket read-ahead lie outside that counter. The application request count includes explicit retries and redirects. A family-round is deferred before its first media request if the remaining budget cannot admit all its unique jobs.

### Screen the full catalogue and test the shortlist

```powershell
$screen = 'results/screen.presto.json'
uv run --locked presto benchmark --mode quick --all-resolvers `
  --pathway fa --record-type A --max-requests 96 --dns-timeout 2 `
  --json $screen --csv results/screen.presto.csv

uv run --locked presto benchmark --mode standard --from-screen $screen --family ipv4 `
  --rounds 3 --segments 2 --max-mib 256 --max-requests 180 --timeout 15 --dns-timeout 3 `
  --json results/standard.presto.json --csv results/standard.presto.csv
```

The screen records the requested A or AAAA lookups, DNS transports, fallback causes, address-set changes and shared addresses. Omit `--record-type` to query both, or supply it twice to choose the query order. Use `--screen-host` for a different DNS name. Profiles with at least one usable answer qualify for the corresponding CDN family on that host. Standard mode repeats DNS resolution on its selected asset, so an imported shortlist records eligibility at screen time. Repeatable `--resolver ID` flags can narrow the import. A large shortlist can exceed whole-round admission. Smaller named groups can repeat the two default controls.

### Create and replay an experiment

```powershell
$programme = 'umc.cmc.5983fipzqbicvrve6jdfep4x3'
$preview = 'umc.cmc.47jh66qqdebv0h4y5lrjwwcpl'
$plan = 'results/foundation.plan.json'
$ledger = 'results/window.presto-ledger'

uv run --locked presto plan --mode standard `
  --programme $programme --preview $preview --stable-variant swnf8j5os `
  --resolution 1920x800 --codecs hvc1.2.20000000.L123.B0 --video-range SDR `
  --pathway ap --sequence 21 --record-type A --family ipv4 `
  --group local=alidns/udp/4 --group public=cloudflare/udp/4,quad101/udp/6 `
  --order alternating --seed 20421 --rounds 2 --segment-mib 3 --save-plan $plan

uv run --locked presto ledger create $ledger --max-mib 256 --max-requests 350
uv run --locked presto benchmark --plan $plan --ledger $ledger --json results/window-1.presto.json
uv run --locked presto benchmark --plan $plan --ledger $ledger --json results/window-2.presto.json
uv run --locked presto ledger status $ledger
uv run --locked presto summarise results/window-1.presto.json results/window-2.presto.json `
  --json results/windows-summary.json
```

This example uses a public *Foundation* trailer observed during Phase 3. Presto fetches a fresh catalogue and manifest and reports unavailable fixed IDs or sequences. Use `--profile hinet/udp/6` for an exact resolver configuration. A group repeats Chongqing Telecom and Chunghwa Telecom by default. Repeat `--control-profile` to select the fixed control set explicitly. `--order` accepts `random`, `listed` and `alternating`. Manual HLS URLs are available for immediate trials. Saved plans use catalogue identifiers and contain no signed URLs.

### Compare pathways, identify edges and observe steering

```powershell
uv run --locked presto benchmark --mode standard `
  --programme $programme --preview $preview --stable-variant swnf8j5os --sequence 21 `
  --pathway ap --pathway fa --pathway ak --record-type A --family ipv4 `
  --rounds 1 --segment-mib 3 --timeout 20 --ledger $ledger `
  --external-attribution --json results/pathways.presto.json

uv run --locked presto benchmark --steering-only --steering-reloads 1 --steering-max-wait 360 `
  --steering-timeout 8 --programme $programme --preview $preview `
  --max-mib 5 --max-requests 10 --ledger $ledger --json results/steering.presto.json
```

Multiple pathways enable exact body hashing automatically, including declared initialisation objects. Use `--verify-hashes` for a single path. The report ranks only verified cross-pathway rounds and retains partial and incompatible evidence. Optional RIPEstat lookups use observed public edge peers and their ASNs and reuse a local cache. Base measurements infer the CDN from local DNS and HTTP evidence. Steering reports server priority and TTL, with optional `--steering-pathway-hint` and `--steering-throughput-hint` values. [Measurement method](benchmark-method.md) · [Report and plan formats](report-format.md)

### Network and DNS

- Active physical adapters come from Windows `Get-NetAdapter -Physical`. The automatic choice uses default-route metrics among active physical adapters. `--interface` accepts the interface name or index. Each measured socket verifies the requested Winsock interface index, the source address from that adapter and the requested remote address and port. Benchmark traffic uses the numeric endpoint from the selected DNS answer. HTTPS verifies the CDN hostname and certificate chain and sends the same hostname in SNI and HTTP Host. Resolver connections for DoH and DoT also verify the service certificate.
- Mihomo `DIRECT` is an outbound policy. TUN routes and DNS interception are separate. Presto bypasses explicit proxies for its sockets and records virtual routes, possible Fake-IP ranges and non-public or unrelated DNS answers. An unbound UDP control runs once when a UDP profile is selected. Catalogue and manifest discovery can use the Windows system route, and discovery traffic never contributes to rankings. A source and peer check is local evidence. It leaves network-level DNS redirection, TUN policy after interception, router policy and ISP routing unverified.
- A resolver profile identifies an operator, DNS transport and DNS endpoint address family. `--resolver-family` defaults to IPv4 and controls the DNS server address. `--record-type` chooses A or AAAA records, and `--family` controls CDN downloads and rankings. Presto retains CNAMEs and TTLs and chases CNAME-only answers with a bounded chain. UDP retries via TCP on truncation, timeout or transport error. Explicit TCP, DoH and DoT are selectable. Encrypted options require published endpoints and bootstrap addresses in the catalogue.
- `resolvers` lists address provenance. Entries carried over from the legacy script may restrict recursion to their subscribers. A historic address or provider label is not a claim of availability from the current connection.

### Media selection and comparison

Each automatic round draws from a shuffled pool of programme IDs and selects a public preview. Discovery uses an undocumented anonymous Apple web catalogue, so catalogue or schema changes may affect it. The manual URL is an alternative. With no explicit pathway, discovery prefers `ap`, then unlabelled variants, then other available pathways.

The video selection prefers full-width 4K HEVC Dolby Vision, then 4K HEVC, then another 4K format, then the best remaining video. It uses manifest average bandwidth, falling back to peak bandwidth. Presto requests the same selected segment objects or byte ranges for every candidate in a round. Duplicate hostname/resource/IP requests share an observation. Candidate order is shuffled for each segment. TLS remains enabled and benchmark requests do not follow redirects away from the pinned host. The test supports unencrypted on-demand media playlists, separate segment objects and HLS byte ranges. Media-only inputs have unspecified codec and resolution if the master is absent.

The result records TCP time, TLS completion, first response byte, total completion, bytes received, available cache headers, and failures. End-to-end goodput includes connection setup and TTFB. Payload goodput uses the interval after the first response byte. The download-to-duration ratio applies only to complete video segments. A range completed in quick mode counts as a successful range, with no duration ratio unless it covered the whole segment. Partial downloads retain their byte counts and timings and contribute to failure rates.

Standard mode ranks IPv4 and IPv6 separately by real-time delivery success rate, HTTP success rate and the median of round-median download-to-duration ratios. A complete segment is on time when its elapsed download time is at most its media duration. Timeouts, incomplete and other failed transfers remain in the denominator. A shared budget cut excludes the whole family-round from comparison and preserves its raw rows. An isolated slow or fast node does not stand in for all the addresses a resolver returns. The report distinguishes all-node results from the best observed node per hostname and retains HTTP completion, median, P10, CV and DNS fallback diagnostics. A rank remains provisional below five completions or two successful rounds. Real-time delivery measures a per-segment deadline. Actual playback also depends on the buffer, ABR and device. [Benchmark method](benchmark-method.md)

## Results and development

By default every benchmark writes schema 3 JSON and UTF-8 CSV under the ignored `results/` directory. `--json` and `--csv` select new files, and `--no-export` keeps only the terminal view. Report files can contain local addresses and adapter names. Signed playlist and segment URLs stay outside the report. The exit status is `0` for a ranked observation, eligible DNS profile or successful steering-only observation, `2` for a run without one of those outcomes or an input or runtime error, and `130` on interruption. `summarise` reads legacy v0.1.0 and v0.1.1 JSON alongside v0.2.0. [Formats and compatibility](report-format.md)

```powershell
uv lock --check
uv sync --locked
uv run --locked pytest tests
uv run --locked ruff check src tests
uv build --no-sources
```

The automated tests use fixtures and mocks. Windows CI checks the lockfile, runs the tests and Ruff, builds the source distribution and wheel, and checks the installed CLI using the bundled resolver catalogue. Intentional network tests are run separately with the CLI. `src/presto/data/` holds the portable JSON catalogues, `hls.py` selects media, `benchmark.py` plans comparable trials and `statistics.py` computes rankings. `windows.py` contains the Windows adapter and socket implementation.

## Licence

Copyright 2026 Aud. Presto is licensed under the Apache License, Version 2.0.
[Full licence text](../LICENSE) · [Copyright notice](../NOTICE)

## Acknowledgements

Aud is Presto's primary author and maintainer. OpenAI ChatGPT and Codex
assisted with project conception, technical research, architecture,
development, testing and documentation. Aud maintains Presto independently of
OpenAI and Apple.
