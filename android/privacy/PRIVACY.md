# Presto Privacy Policy

**Application:** Presto for Android TV

**Policy version:** 1.0

**Effective date:** 19 December 2026

## 1. About Presto

Presto is an independent, free and open-source software project maintained by Aud. Presto for Android TV provides DNS benchmarking, streaming delivery diagnostics and playback diagnostics using publicly available Apple TV trailers.

Presto is distributed through GitHub under the Apache License, Version 2.0. Third-party content, services and materials remain subject to their respective rights and terms.

Presto does not require an account, an Apple device, an Apple account or an Apple TV subscription. It is not affiliated with, endorsed by or sponsored by Apple.

This policy explains how Presto for Android TV processes information, communicates with external services and handles locally stored data. It does not cover the separate Presto Windows command-line application.

Certain core functions of Presto require network communications. The optional online CDN location lookup feature requires your separate permission.

## 2. Local data processing

Presto is designed to process information on your device rather than send it to a central service operated by the maintainer.

Depending on the features you use, Presto may process the following categories of information:

- **Network information:** IP addresses, network interfaces, connection types, DNS configuration, Private DNS settings and observable VPN status, where available.
- **Benchmark information:** DNS responses, CDN addresses, media characteristics, transfer timings, download speeds, measurement timestamps, errors and other technical evidence required to produce benchmark results.
- **Playback information:** Programme and trailer information, playback settings, start-up and rebuffering measurements, observed video and audio characteristics, CDN delivery information, playback events, session outcomes and other diagnostic evidence.
- **Application settings:** Benchmark preferences, measurement plans, configurations associated with saved benchmark reports, applicable measurement budget records, language and appearance preferences.
- **Programme metadata and artwork:** Programme and trailer titles, identifiers, associated media information and artwork used to present available content.
- **Online CDN location information:** Where separately authorised, IP-based location estimates for eligible CDN servers, together with the information required to manage your permission, local cache and service usage limits.
- **Temporary operational information:** Media request URLs, necessary request parameters and media data required for benchmarking, playback and related operations.

This information is used to provide the application's functions, produce diagnostic results, maintain local history, present programme information and support subsequent use of Presto.

**Benchmark reports**

Locally stored benchmark reports may contain information about your network environment, including local IP addresses, DNS addresses, CDN addresses, network identifiers and precise measurement timestamps.

These reports are kept in private application storage. Exporting a report creates a separate copy without removing the original.

**Playback reports**

Presto automatically saves eligible, finalised playback reports to private application storage. These may include reports from sessions that have completed, been stopped, skipped to the end, failed or been interrupted, provided that the applicable report generation conditions have been met.

Saved playback reports may contain programme and trailer names, necessary content and record identifiers, the session's end time and outcome, playback measurements, observed media characteristics, diagnostic events, playback position, media duration, DNS information and actual CDN delivery evidence.

Reliable CDN location information obtained from native delivery evidence may also be retained.

Saved playback reports do not contain your own public or local source IP addresses, Wi-Fi network identifiers, hardware addresses, unnecessary device identifiers or location estimates obtained from the optional third-party online lookup service.

Playback position and media duration are retained for diagnostic purposes, not to restore playback progress.

Saved reports do not contain the complete playback session or an executable playback configuration. Presto does not use playback history to restore previous playback sessions or playback setup after an application restart.

**Data minimisation**

Signed media URLs, sensitive request parameters and credentials are not retained in diagnostic reports or application logs. Media data is processed as needed for benchmarking and playback and is not retained as video files.

Presto does not include advertising, user tracking, usage analytics, telemetry, automatic crash-report uploads or cloud synchronisation. It does not actively collect persistent device identifiers, request access to your device's geographical location or access your viewing history in other applications.

## 3. Network communications

Although Presto processes diagnostic results locally, certain core functions of Presto require network communications with external services.

When you use benchmarking, playback or related programme and media features, Presto may communicate with:

- Apple services to discover publicly available programmes and trailers and obtain associated media information.
- DNS services used by your network or selected in your application configuration.
- Content delivery networks (CDNs) that deliver the requested media resources.
- Artwork delivery services to retrieve programme images.

These communications support hostname resolution, programme and trailer discovery, playback preparation, media delivery, benchmarking and the presentation of programme information.

Some requests may take place whilst you browse available content or prepare a benchmark or playback session, before the actual measurement or playback begins.

Depending on the request and the service involved, external services may observe your connection's source IP address, DNS queries, requested resources, request timestamps and other technical information normally associated with network communications.

These services may process or retain such information under their own policies and may operate in countries or regions other than your own. Presto does not control their infrastructure, logging practices or data retention periods.

Presto uses HTTPS for catalogue, media and artwork requests, with certificate and hostname verification enabled. DNS communications use the applicable network resolver or the DNS transport selected for the relevant operation.

**Artwork**

Presto may retrieve programme posters, background images and other artwork using remote image references provided by the Apple programme catalogue.

Artwork forms part of programme presentation. Presto may prepare images in advance whilst the application is in the foreground, and request images as needed when you browse content. The public distribution does not provide a separate artwork setting or download a complete offline artwork library.

The services delivering artwork may observe your connection's source IP address, the requested image resources and other ordinary network request information.

**Network Diagnostics**

The standalone Network Diagnostics page reads locally available network information. It does not perform additional external lookups to identify your public IP address, Internet service provider or geographical location.

Playback Diagnostics uses evidence obtained during the relevant playback session. Where separately authorised, the optional online CDN location lookup feature may supplement eligible playback diagnostic information.

Historical playback reports are available offline. Opening a historical report does not initiate a new playback session, media measurement, artwork request or online location lookup.

**Optional online CDN location lookup**

Online CDN location lookup is optional and disabled by default. It requires your separate, informed permission and is intended only for users aged 18 or over.

Declining or disabling this feature does not affect playback, benchmarking, history access or other local diagnostic features.

*Purpose and data transmission*

When enabled, Presto may send the IP address of an eligible CDN server directly to FreeIPAPI over HTTPS to estimate its geographical location.

FreeIPAPI can also observe your public IP address, the time of the request and other connection and request information needed to provide the service.

Presto does not include programme titles, playback progress, Apple account details, signed media URLs, local network addresses or persistent device identifiers in these requests.

This feature does not look up your own geographical location. Lookup requests and results are not routed through a server operated by the maintainer.

Online lookups are performed only when an eligible CDN server address is available and an estimate is needed during an active foreground playback session. Presto does not perform periodic background location refreshes or initiate lookups when you open historical reports.

*Third-party processing*

FreeIPAPI provides the online geolocation service. Its free API servers are located in Europe, although your request information may be processed outside your country or region.

FreeIPAPI may retain request logs for monitoring, performance and debugging. Its published Privacy Policy does not specify a fixed retention period for these logs.

Further information about the service and its data processing practices is available from:

**FreeIPAPI**

AltdorferStr 6

40237 Düsseldorf

Germany

Email: support@freeipapi.com

Website: https://freeipapi.com/

Terms of Use: https://freeipapi.com/terms

Privacy Policy: https://freeipapi.com/privacy

These are the service's publicly stated contact details. Its full registered legal identity has not been independently verified by Presto.

*Age and shared devices*

On shared devices, this feature should only be enabled and used by eligible adults.

Your permission is stored locally for the application installation and may remain in effect when another person uses the same installation.

Presto does not collect dates of birth, identity documents or biometric information to verify users' identities or ages.

*Accuracy and data sources*

IP-based locations are estimates and may not reflect the actual physical location of a CDN server. This feature does not change network routing, playback quality or benchmark measurements.

Information about identified upstream data sources and applicable licences is available under Settings → Third-party licences.

Local retention and withdrawal arrangements for online location information are explained in section 5 of this policy.

**External applications**

When you choose Watch on Apple TV, Presto passes the relevant programme link to the official Apple TV application on your device, where supported.

Your subsequent use of that application is subject to the relevant service's own terms and privacy policy.

Presto does not access your Apple account information or viewing history in the external application. Such viewing activity is not included in Presto's playback history.

Presto does not automatically transmit your diagnostic reports, playback history or application usage information to the maintainer.

## 4. Report exports and data sharing

Presto allows you to export benchmark reports for your own records, technical analysis or voluntary sharing.

Two benchmark report export options are available:

**Redacted report**

This is the default export option. It removes local source IP addresses, private network identifiers and other specified sensitive information whilst retaining useful diagnostic evidence.

Redacted reports retain DNS addresses, which may include addresses on your local network, public CDN IP addresses and precise measurement timestamps.

Redacted reports are not necessarily anonymous. The information they contain may still reveal aspects of your network environment or allow indirect identification when combined with other information.

**Full technical report**

This option retains more detailed measurement evidence and may contain local IP addresses, network identifiers and precise measurement timestamps.

Presto presents a separate privacy warning before you proceed with a full technical report export.

Both export options preserve the original locally stored report. Private configurations associated with historical benchmark reports are not included in exported reports.

You may also export compatible benchmark measurement plans.

Exports require your explicit action. Presto does not automatically upload exported files or share them with the maintainer. You choose where to save them, subject to the storage facilities supported by your device.

Playback reports are intended for local viewing and management. Presto does not provide a built-in function to export, copy or share playback reports.

Review reports carefully before sharing them, particularly when publishing them publicly or sending them to other people.

## 5. Data retention and deletion

**Benchmark and playback history**

Presto retains locally stored benchmark and playback reports until you choose to delete them. These reports do not automatically expire. Saved playback reports are not automatically removed based on the number of stored reports.

You can delete individual reports or clear the corresponding history within the application.

Deleting a benchmark report also removes its associated private historical configuration, where one exists.

Benchmark and playback history are managed independently. Clearing one does not clear the other.

Clearing either history does not remove independent benchmark measurement plans, measurement budget records, artwork caches, GeoIP permission or unrelated application preferences.

Playback reports are saved after eligible sessions have been finalised. If the application process ends before saving is complete, the report may not be retained. Presto does not reconstruct an unfinished playback session following an application restart.

**Application settings and operational information**

Application preferences are retained until changed, reset or removed. Benchmark measurement plans and applicable budget records are retained locally according to their respective storage and management mechanisms.

Playback setup is retained only within the current application process. It is not saved for restoration after an application restart.

Temporary operational and export data is retained only as needed for the relevant operation and is removed when no longer required.

**Programme metadata and artwork**

Programme and trailer metadata may be cached locally for reuse. Cached metadata has a freshness period of 24 hours and may be refreshed when required.

Artwork may be cached in process memory to reduce repeated downloads and improve the browsing experience. Reuse is limited to 15 minutes and subject to applicable HTTP caching instructions. Presto does not maintain an artwork image or HTTP disk cache.

**Online CDN location information**

Where you have authorised online CDN location lookup, Presto maintains a local cache of up to 256 successful lookup results.

Each result may be used for up to 24 hours from the original lookup, including across application restarts. Expired results are no longer used and are removed during normal cache maintenance.

Presto does not upload, synchronise or include this cache in its backup arrangements.

Presto may temporarily retain failed lookup information in memory and limited provider cooldown information to avoid repeated requests and respect service limits.

Your current permission decision and the information necessary to identify the applicable consent notice are retained locally so that Presto can respect your choice.

Online location estimates are not included in saved playback reports. Historical reports may retain reliable location information obtained independently from native CDN delivery evidence.

Opening a historical report does not perform a new location lookup or retrieve online estimates from the GeoIP cache.

**Withdrawing online location permission**

You can withdraw permission at any time under Settings → Privacy.

Presto stops further lookups, cancels outstanding requests where possible, clears its local GeoIP cache and removes retained online location estimates from its diagnostic results and displays.

A minimal provider cooldown record containing no target IP address may remain until its expiry to respect service usage limits.

Withdrawal does not delete independently obtained native CDN location information or saved playback reports. Equally, deleting playback history does not withdraw your online location permission or clear the independent GeoIP cache.

Withdrawal does not automatically delete records already held by FreeIPAPI.

**Removing application data**

You can remove Presto's private application data using the data-clearing facilities provided by Android.

Deleting data within Presto does not delete copies that you have previously exported or shared, nor does it remove information held independently by external services.

Cache expiry determines whether cached information remains eligible for use. It does not guarantee immediate physical removal from the underlying storage medium.

Deletion removes information from the application's accessible storage. It does not guarantee physical erasure or make information irrecoverable from all storage media.

## 6. Backups and device transfers

Presto is designed to exclude its private application data from automatic system backups and device transfers using the mechanisms supported by Android.

This includes locally stored diagnostic reports, private configurations, application preferences and online CDN location information.

The availability and behaviour of these mechanisms may vary between Android versions and device manufacturers.

Ordinary application updates are intended to preserve existing local application data. Clearing application data or uninstalling the application may remove locally stored reports, configurations, caches and preferences.

Presto does not provide cloud synchronisation or cross-device restoration of playback history.

You can retain benchmark reports and compatible measurement plans independently by exporting them manually.

Exported files are subject to the privacy, access, backup and synchronisation settings of the storage location you choose.

Presto cannot control how external storage providers, other applications or recipients subsequently handle these files.

## 7. Technical support and feedback

Presto is maintained by Aud, an independent open-source developer. Technical support and feedback are handled through public GitHub Issues.

Presto does not automatically send diagnostic information, application logs or crash reports to the maintainer.

If you choose to request technical support or provide feedback, you may voluntarily supply a description of the issue, selected diagnostic information or other relevant details.

Information voluntarily provided to the maintainer may be processed to respond to your enquiry, investigate technical issues, improve Presto and comply with applicable legal obligations.

Information under the maintainer's control is retained only for as long as reasonably necessary for these purposes or as required by applicable law.

Technical discussions may remain relevant after an issue has been resolved and may be retained as part of the project's development history, subject to applicable data protection requirements.

Please review any files or technical information before sharing them.

Do not include unnecessary personal information, credentials, signed media URLs or unredacted diagnostic reports in public submissions.

Information submitted through public GitHub Issues, comments or attachments may be visible to others and may be copied or retained independently.

GitHub processes information in accordance with its own Privacy Statement:

https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement

**Contacting the maintainer**

For technical feedback and privacy-related enquiries, you may contact the maintainer through the Presto GitHub repository:

https://github.com/aud-sin/presto/issues

If you wish to request the correction or removal of information you have previously submitted, please refer to the relevant issue or comment without disclosing additional personal information.

Do not submit identity documents or other sensitive information through public Issues. Where a request requires confidential information, an appropriate non-public means of communication should be arranged as necessary.

The maintainer can only manage information within the scope of their access, authority and applicable legal obligations. Removal of information from the repository does not guarantee that copies held by GitHub or other parties will also be removed.

## 8. Your choices and rights

Presto is designed to give you control over the information processed and stored by the application.

You can choose whether to:

- Initiate or stop a benchmark or playback session.
- View your locally stored benchmark and playback reports.
- Delete individual reports or clear the corresponding history.
- Export a redacted or full technical benchmark report, select its storage location and decide whether to share it.
- Grant or decline permission for online CDN location lookup.
- Withdraw previously granted online location permission.
- Remove the application's private data through Android's data management facilities.

You do not need to provide information to the maintainer to use the application's core functions.

Depending on applicable law, you may have rights relating to your personal data, including rights of access, correction, deletion, restriction or objection, data portability and the right to lodge a complaint with a relevant supervisory authority.

Where these rights apply to information held by the maintainer, you may exercise them using the contact arrangements described in section 7 of this policy.

Presto does not maintain a central copy of your locally stored benchmark or playback history. Information held exclusively on your device is managed through the application and Android's data management facilities.

For information held independently by FreeIPAPI, you may contact the service at support@freeipapi.com regarding its data processing practices and your applicable data protection rights.

Requests concerning personal data held independently by GitHub should be directed to GitHub through its official privacy contact channels.

These arrangements do not limit any rights you may exercise in relation to processing for which Presto or its maintainer is responsible.

Nothing in this policy is intended to limit any rights you have under applicable law.

## 9. Changes to this policy

This policy may be updated to reflect changes to Presto's features, data processing practices or applicable requirements.

Each version of the policy identifies its version number and effective date.

The policy version is managed independently of the application version. Application updates that do not change this policy do not require a new policy version or effective date.

The policy is included within the application and can be read without an Internet connection. Published versions are also made available through the Presto GitHub repository.

Where changes materially affect the processing of your information, appropriate notice will be provided and any necessary consent will be obtained in accordance with applicable law.

Where changes materially affect the separately authorised online CDN location lookup feature, Presto will obtain renewed permission where required.

The current policy is available within Presto under **Settings → Privacy → Privacy Policy**.
