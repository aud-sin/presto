# Changelog

## Android v0.2.5

- Added touch navigation and adaptive portrait and landscape layouts for Android phones.
- Added compact phone playback controls, a seekable timeline, bottom sheets for track selection, and an adaptive diagnostics panel.
- Opened Benchmark and Playback History records in dedicated detail pages on phones.

## Android TV v0.2.2

- Added DNS configuration export to Clash Meta for Android from Benchmark Results and History.
- Retained the selected ordinary UDP or TCP DNS profile and IPv4 or IPv6 endpoint in a separate DIRECT configuration.
- Localised the suggested configuration name to the app language.

## Android TV v0.2.1

- Enhanced HDR and Dolby Vision dynamic range identification.
- Added dynamic range to Playback Diagnostics and video quality change events.
- Added dynamic range and applicable profiles to Playback Reports.
- Improved declared bandwidth association and video field presentation.

## Android TV v0.2.0

- First public Android TV release with Benchmark, Playback, History, Network Diagnostics and Settings.
- Includes native playback diagnostics, optional consent-based CDN location lookup, bilingual interface and Privacy Policy 1.0.
- See the [user guide](user-guide.md) and [measurement reference](measurement-reference.md) for capabilities and limitations.

## Windows CLI

## v0.2.1

- Excluded private development artefacts from Windows distribution inputs.
  Existing measurement behaviour and report contracts are unchanged.

## v0.2.0 - CDN Intelligence Update

- Added unsigned, replayable measurement plans with fixed catalogue and
  segment identities, named resolver groups, controls and deterministic
  candidate ordering. Automatic public trailer discovery remains available.
- Added whole-family budget admission and a persistent shared ledger for
  application HTTP body bytes, request attempts and interrupted reservations.
- Added complete video and initialisation object hashing for HLS pathway
  comparisons. Cross-pathway rankings require verified object equivalence.
- Added structured CDN attribution, optional cached origin ASN lookups,
  hostname-specific DNS screens and bounded Content Steering observations.
- Introduced JSON report schema 3 and local report summaries. The summary
  reader supports v0.1.0 and v0.1.1 reports, and compares compatible windows
  using shared controls. [Report and plan formats](report-format.md)

## v0.1.1

- Prepared the first tagged Windows release with quick DNS screening and
  complete-segment benchmarking for public Apple TV trailers.
- Added on-time segment delivery as the primary standard ranking metric and
  excluded budget-cut family-rounds from comparisons while retaining their
  observations. [Benchmark method](benchmark-method.md)
