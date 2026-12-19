# Benchmark ordering and admission

## v0.2.0 planned experiments

Presto fetches a new manifest and verifies fixed identifiers and sequence
choices. Groups within a round share the realised asset and sequence list.
Each group refreshes DNS and runs its own IPv4 or IPv6 transfer cohort.
The planner deduplicates by target host, port, path, query, address and
effective byte range. Hosted initialisation and video references can share
one network job when every request component matches. Each logical video
segment keeps its own media deadline.

Admission takes place after DNS. Charge the per-object cap for each planned
whole-object request, or the exact range length for a bounded range. A range
larger than the cap produces a payload-limit failure without a request.
If either the request or byte estimate exceeds the remaining allowance,
defer the whole family-round and retain the DNS and ordered job evidence.
All admitted peers see the same requested sequences. A network timeout,
truncated body or per-object size failure still counts as a failed slot.

For a cross-pathway experiment, require a common preview and stable video
variant, matching codecs, supplemental codecs, resolution, dynamic range,
frame rate and peak bandwidth. The declared average may differ by at most
2 bit/s, the observed variation across the Phase 3 rows. Pairing compares
the complete playlist timelines, including `EXTINF`, starting sequence,
discontinuity, gap and range semantics, and any programme date-time. A
full-body SHA-256 is evaluated separately for each sampled video object and
associated initialisation object. A ranked family-round requires at least one
matching complete body per pathway for every requested object and no complete
conflicting bodies. Failed jobs remain in eligible rounds if other jobs
verify the same objects. A matched byte sample applies to its object only.

The v0.1.1 real-time ranking below remains the basis for standard comparisons.
Resolver rankings stay within their group and transfer family. Pathway
rankings use the deduplicated video jobs for each pathway's observed
hostnames and keep their failures. Initialisation jobs are verification
evidence outside the video deadline metric. Match repeated time windows using
common controls and confirmed experiment identity. [Format and compatibility](report-format.md)

### Android encrypted DNS bootstrap

Static profiles connect using the configured primary numeric address.
A Dynamic profile first obtains the resolver's address on the selected
Android network. Each submitted platform lookup uses one application
request and zero HTTP body bytes. A successful result can be reused for the
same network, hostname and endpoint family in the run at zero additional
request cost. Target DoH and DoT are admitted separately. DoH retains its
HTTP body reservation and settlement.

The DNS attempt deadline and remaining Controlled run time constrain
Bootstrap and target lookups. Bootstrap elapsed time is separate from target
DNS latency and contributes to actual overall run time. A target skipped
before submission has unknown DNS latency. Platform wire attempts remain
unknown. Bootstrap failures follow the existing eligibility rules and budget
cuts or interruptions retain evidence without ranking the affected family-round.

## v0.1.1 real-time delivery

Standard mode asks whether the selected complete segment arrives in at most its media duration. End-to-end download time starts before socket connection and includes TCP, TLS, first-byte latency and the response body. Divide that elapsed time by the segment's `EXTINF` duration. A verified complete segment with a ratio at or below 1.0 meets the deadline. A complete segment above 1.0 succeeds at HTTP delivery and misses the media deadline. Timeouts, partial bodies, invalid responses and other transfer failures miss the deadline as well. The threshold is a delivery metric. Real playback also depends on the buffer, the chosen rendition, connection reuse and other player behaviour.

## Comparable outcomes

1. Within a round, all CDN candidates for an IP family receive the same selected video resources. Each resolver contributes all its usable returned addresses. If two resolver profiles lead to the same request, Presto performs one transfer and credits the observation to both profiles.
2. For each hostname, count on-time transfers across the returned address and logical segment slots. Failed slots stay in the denominator. A hostname with no usable DNS answer contributes a zero for that round. Average the hostname rates within each round, then weight the compared rounds equally. The report also gives completed and on-time slot counts and the unweighted fraction of on-time attempted slots. The raw HTTP transfer success fraction and host/round-weighted HTTP success rate remain separate fields.
3. Rank by higher real-time delivery success rate, then higher host/round-weighted HTTP success rate, then lower median of the per-round median download-to-media duration ratios for complete segments. The last criterion compares dimensionless values and weights rounds equally. Larger fragments and hosts with more addresses therefore have less influence on the ordering than when comparing pooled Mbps alone. Ties share a rank. P10, median and population coefficient of variation for end-to-end and payload goodput remain descriptive. Missing P10 and CV stay unknown for a single speed observation.
4. A shared budget that truncates DNS or media collection excludes that whole family-round from the comparison. Its DNS outcomes, failed or partial transfers, and skipped requests remain in the raw report. An ordinary network timeout and a transfer that hits its configured per-segment size limit are scored as failures in comparable rounds. A ranked result is provisional below five successful transfers or two successful rounds.

The best observed node is diagnostic only. Results for each fixed hostname and IP cover the rounds in which that pair was tested. The best entry shows its observed versus eligible rounds and can have much less coverage than the resolver's all-node result. It does not participate in the resolver ranking. DNS diagnostics show usable-answer rate, failures, anomaly counts, successful lookup latency including any fallback and CNAME exchanges, and the outcomes of TCP fallback. Budget-limited lookups are separately identified. The DNS measurements support diagnosis without an arbitrary weighting factor in the ranking.

## Quick modes

An ordinary quick run uses small ranges. It reports provisional comparisons ordered by range completion, speed and variation. It leaves real-time delivery unknown. Whole-catalogue quick screening tests DNS only on the observed `ap` delivery hostname. A profile becomes eligible for a CDN address family if it gives a usable answer for that family at least once during the screen. All query outcomes remain visible, including refusals, timeouts, invalid or synthetic answers and untested entries after a budget cut. Standard imports resolve again using the chosen profile IDs, preserving the original DNS transport and DNS endpoint family. Neither previous CDN addresses nor range transfer speeds are used for screening eligibility.
