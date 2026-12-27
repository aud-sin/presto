# Presto

**DNS benchmarking and streaming diagnostics**

English | [简体中文](README.zh-CN.md)

Presto is an independent, free and open-source project for understanding DNS resolution, media delivery and streaming playback performance using publicly available Apple TV trailers.

Presto provides two independent clients: a native application for Android TV and a command-line tool for Windows. They share measurement principles and selected portable data formats, whilst maintaining their own features, versions and release schedules.

No Apple device, Apple account or Apple TV subscription is required.

## Android TV

Presto for Android TV v0.2.2 brings controlled media delivery measurements and playback diagnostics to the television, with a native interface designed for remote control. The latest update adds configuration export to Clash Meta for Android from Benchmark Results and History.

### Benchmark

Compare DNS services and their observed media delivery performance under defined measurement conditions.

- Compare the current network DNS with selected DNS services.
- Configure supported DNS protocols, network connections and media IP versions.
- Measure complete video segment delivery, download success and download speed.
- Review DNS resolution and observed CDN connection evidence.
- Import and run compatible measurement plans for controlled experiments.
- View, manage and export benchmark reports.
- Export a measured ordinary DNS profile to Clash Meta as a separate DIRECT configuration.

Standard benchmarks prioritise on-time segment delivery rather than download speed alone.

### Playback

Play public Apple TV trailers within Presto and examine the behaviour of individual playback sessions.

- Browse programmes and select available trailers.
- Choose a DNS service before playback; select supported native video and audio tracks during playback.
- View live playback diagnostics and recorded events.
- Examine video and audio characteristics, media bitrate, download speed, buffering and dropped frames.
- Inspect observed DNS, CDN provider, location and media connection information.
- Review start-up time, rebuffering and other session results.
- Revisit locally saved playback reports.

Supported media formats, including 4K, Dolby Vision and Dolby Atmos, depend on the available trailer, compatible media selections and device capabilities.

Playback reports describe sessions within Presto. They do not measure playback inside the official Apple TV app.

### Additional features

- **History:** Independently manage benchmark and playback records.
- **Network Diagnostics:** View locally available network information without modifying network settings or running a speed test.
- **Appearance:** Light, Dark and Automatic.
- **Languages:** English and Simplified Chinese.
- **Artwork:** Prepare programme images whilst the app is in the foreground and load them as needed.
- **Optional online CDN location lookup:** Estimate CDN server locations with separate permission.

### Getting started

Download the applicable Android TV APK from [GitHub Releases](https://github.com/aud-sin/presto/releases) and install it using a supported installation method on your device.

Android TV 8.0 (API 26) or later is required. Consult the corresponding release notes for tested compatibility, installation requirements and known limitations.

Presto does not require you to change your system DNS settings. Benchmarking and playback require the applicable eligible network conditions, including a VPN-free environment.

### Documentation

- [Android TV user guide](docs/user-guide.md)
- [Measurement reference](docs/measurement-reference.md)
- [Privacy Policy](android/privacy/PRIVACY.md)
- [Android build instructions](android/README.md)

## Windows CLI

Presto for Windows is a Python command-line tool for controlled DNS benchmarking and CDN delivery research.

The Windows CLI v0.2.1 builds on the v0.2.0 CDN Intelligence Update and supports:

- DNS screening and complete-segment benchmarking.
- Reproducible measurement plans and shared measurement budgets.
- HLS pathway comparisons with object equivalence verification.
- Evidence-based CDN attribution.
- Optional external network attribution.
- Limited HLS Content Steering observations.
- Structured JSON and CSV reports and compatible measurement summaries.

The Windows CLI does not require the Android TV application.

### Getting started

Install [uv](https://docs.astral.sh/uv/getting-started/installation/) and follow the [Windows CLI guide](docs/windows-cli.md).

Run the following commands in PowerShell from the repository checkout:

```powershell
uv sync --locked
uv run --locked presto doctor
uv run --locked presto resolvers
uv run --locked presto benchmark --mode quick
```

Quick measurements provide provisional connectivity and range-delivery observations. Use Standard mode for complete-segment delivery comparisons.

### Technical documentation

- [Windows CLI guide](docs/windows-cli.md)
- [Benchmark method](docs/benchmark-method.md)
- [Report and measurement plan formats](docs/report-format.md)

## Understanding the results

Presto is designed to help users investigate streaming delivery, not to recommend a universally fastest DNS service or CDN.

Benchmark results depend on the selected media, network conditions, resolver responses, delivery endpoints and measurement coverage. A successful benchmark does not guarantee uninterrupted playback.

Playback diagnostics describe observable behaviour within an individual session. Media declarations, requested selections, effective media characteristics and physical device output are not necessarily the same.

CDN attribution and location information depend on available evidence. An IP location estimate does not independently establish a server's physical location.

Public trailers may use different media and delivery arrangements from full programmes. Presto is not a general Internet speed test, streaming accelerator, automatic DNS optimiser or client for subscription content.

## Privacy

Presto for Android TV does not collect telemetry, display advertising, track users for advertising purposes or automatically upload diagnostic reports.

Reports are stored locally. You choose whether and where to export benchmark reports. Playback reports are for local viewing and management only.

Benchmarking, playback and related features communicate with Apple, DNS services and content delivery networks as needed. Artwork presentation requires image requests. These services may see your connection's source IP address.

Optional online CDN location lookup is disabled by default, requires separate permission and is intended for users aged 18 or over. Permission can be withdrawn in Settings.

For further information about data processing, external services, retention and your choices, read the [Android TV Privacy Policy](android/privacy/PRIVACY.md).

The Windows CLI is a separate client with its own network behaviour, local files and reporting arrangements. Refer to the [Windows CLI guide](docs/windows-cli.md) for applicable technical and privacy information.

## Third-party services and data sources

Presto for Android TV optionally uses [FreeIPAPI](https://freeipapi.com/) to estimate CDN server locations. Use of this service is subject to its [Terms of Use](https://freeipapi.com/terms) and [Privacy Policy](https://freeipapi.com/privacy).

**[IP Geolocation by DB-IP](https://db-ip.com/)**

FreeIPAPI identifies IP Geolocation by DB-IP as one of its data sources, licensed under [Creative Commons Attribution 4.0 International (CC BY 4.0)](https://creativecommons.org/licenses/by/4.0/).

Geographical names may be normalised or localised by Presto for display purposes.

Third-party content, services and materials remain subject to their respective rights and terms. Presto's software licence does not relicense third-party materials or services.

## Technical feedback

Report reproducible issues or suggest improvements through [GitHub Issues](https://github.com/aud-sin/presto/issues).

Please identify the relevant client, version, environment and steps to reproduce the issue. Diagnostic information is optional.

**Before sharing diagnostic information:**

- Review the contents of any report, screenshot or log.
- Prefer a reviewed redacted benchmark report where applicable.
- Redacted reports are not necessarily anonymous. They may retain DNS addresses, public CDN IP addresses and precise measurement timestamps.
- Do not publish unredacted diagnostic reports, credentials, signed media URLs or unnecessary private network information.

GitHub Issues, comments and attachments may be publicly visible and may be copied or retained by others.

GitHub processes information in accordance with its own [Privacy Statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement).

For privacy-related enquiries, refer to the contact arrangements in the [Android TV Privacy Policy](android/privacy/PRIVACY.md). Do not submit sensitive personal information through public Issues.

## Releases and development

Android TV and Windows CLI releases are maintained independently.

- [GitHub Releases](https://github.com/aud-sin/presto/releases)
- [Changelog](docs/changelog.md)

## Licence

Copyright © 2026 Aud.

Presto is licensed under the Apache License, Version 2.0.

[Full licence text](LICENSE) · [Copyright and third-party notices](NOTICE)

## Acknowledgements

Aud is Presto's primary author and maintainer.

OpenAI ChatGPT and Codex assisted with project conception, technical research, architecture, development, testing and documentation.

Aud maintains Presto independently of OpenAI and Apple.

Presto is not affiliated with, endorsed by or sponsored by Apple.
