# Presto for Android · User guide

English | [简体中文](user-guide.zh-CN.md) · [Project README](../README.md) · [Privacy Policy](../android/privacy/PRIVACY.md)

## 1. Welcome to Presto

Presto is an independent, free and open-source application for Android phones and televisions, maintained by Aud. It helps you understand DNS resolution, media delivery and playback performance using publicly available Apple TV trailers. It does not require an Apple device, Apple account or subscription. Presto is not affiliated with, endorsed by or sponsored by Apple.

**Benchmark** compares DNS services and media delivery under defined measurement conditions. It downloads selected media samples without presenting the trailer as a playback session. It does not change your system DNS settings.

**Playback** lets you play a public trailer within Presto and examine the observed video, audio, delivery, start-up and interruption behaviour of that session. Results from Benchmark do not guarantee the same playback experience.

Presto is not a general Internet speed test, streaming accelerator, automatic DNS optimiser or client for subscription programmes. Public trailers may use different media and delivery arrangements from full programmes. Measurements inside Presto do not describe playback inside the official Apple TV app.

## 2. Finding your way around

On a phone, use the bottom navigation bar to switch destinations and the top Back button to return from a detail page. On a television, use the remote's directional buttons to move focus, OK to confirm and Back to return. Open the navigation menu to switch destinations.

| Destination | Purpose |
| --- | --- |
| Benchmark | Configure a controlled media delivery comparison. |
| Playback | Select and play a trailer, then examine its diagnostics. |
| History | Review independently managed Benchmark and Playback records. |
| Network Diagnostics | Read local network information without changing settings or running a speed test. |
| Settings | Manage appearance, language, applicable privacy options and product information. |

Artwork is prepared whilst the app is in the foreground and loaded as needed when available. There is no separate artwork setting. Online CDN location lookup is a separate optional feature requiring explicit permission. Neither is required for the core measurement features. The Windows CLI is a separate product with compatible measurement principles and selected portable formats, not a requirement for using the TV application.

## 3. Your first benchmark

Open Benchmark. For a simple first test, leave Current network DNS selected, keep the network and programme on Automatic, and leave the advanced settings unchanged. The ordinary initial configuration uses one round, one complete video segment and IPv4 media delivery. Select **Start test** when the required configuration is ready.

One valid DNS selection is enough to run a test; comparing services requires more than one comparable selection. Changing preferences does not automatically start a measurement. The app remembers ordinary benchmark preferences separately from an active imported plan or historical retest.

## 4. Choose DNS and a network

Current network DNS uses Android's resolver policy on the selected network, including applicable caching and Private DNS behaviour. A named ordinary Benchmark service uses its supported default explicit IPv4 UDP profile, with permitted TCP fallback. Advanced DNS configuration allows supported exact profiles, including encrypted protocols and different endpoint families. More than one profile can be tested for a service; removing the service also removes its selected profiles. Browsing the catalogue is not itself a measurement. Retired or unsupported choices must be resolved before a new ordinary run; compatible historical configurations and plans may retain supported Legacy profiles.

Dynamic DNS endpoints may require a bootstrap lookup before the actual media hostname lookup. Bootstrap is separate evidence and can have separate timing and request accounting. A DNS endpoint IP version is not the requested DNS record type or the media connection IP version.

Automatic network selection uses an eligible default physical connection or an eligible sole candidate. Where the choice is ambiguous, confirm the applicable connection. Previously selected transport preferences do not prove that a later network is the same one. A missing or ineligible connection requires review. Benchmark requires a VPN-free environment; follow an applicable app prompt if you choose to proceed. Presto does not disconnect a VPN, change router settings or bypass network policy itself.

Media and measurement DNS connections use the applicable selected Android network and local binding evidence. Catalogue/media discovery can use the app's default network independently; this does not prove all network requests use the same route. Upstream routing remains unverified.

## 5. Advanced settings and test material

Choose a bundled programme or Automatic. Automatic discovery tries the eligible programme priority list and uses the first compatible material with the requested consecutive segments; subsequent rounds refresh the same programme rather than silently substitute another. If no suitable material can be found, the run reports the failure. A fixed programme, preview or rendition constraint is checked against current discovery. Preview choices may depend on previous discovery or a compatible imported plan. A retained identifier does not guarantee continued availability.

Video quality preferences constrain the selected media; a fixed requested resolution can require an exact matching declaration. This is not a claim about the television's physical output. Set media IP family, additional A/AAAA questions, round and segment counts, order and pacing through the applicable advanced controls. Extra DNS record types and the resolver endpoint family are independent of the transfer family.

Ordinary benchmarks use a finite schedule, bounded requests, per-attempt deadlines and object-size guards. They do not have a single fixed aggregate traffic, request or whole-run time allowance. Controlled plans can impose such allowances. Larger objects, more profiles and more rounds can increase usage; progress and usage are observations, not promises about the size or time of a future test.

## 6. Running and interpreting a benchmark

During a run, Presto discovers the media, resolves the relevant names, determines eligible jobs and measures delivery. A shared physical request is performed once when its request identity matches, and the resulting evidence is credited to each applicable profile. The same selected media sequence is used across comparable candidates within a round.

Progress reflects actual work. A determinate job count, where shown, applies to admitted physical jobs in the applicable group and family-round, not every logical slot or the entire run. Usage includes received HTTP body bytes, including eligible partial responses, and application request attempts; it is not a complete measurement of wire traffic. Cancel stops the run; Back requests confirmation in the applicable running view. Leaving the foreground or losing the required network can end the run. Partial and failed evidence is retained according to the measurement contract.

Standard results prioritise on-time download rate, then download success rate, then the applicable download-to-duration ratio statistic. Download speed is the median end-to-end goodput of qualifying successful transfers. A successful download may still miss its segment deadline. Comparisons and differences against Current network DNS apply within the same comparable group and media IP family. Service details show DNS evidence, sample counts, observed nodes and realised media information. The best observed node is diagnostic only.

Results with limited coverage are Provisional; Quick results are always provisional and describe range completion and goodput rather than the Standard on-time rate. Unranked does not mean zero speed or no useful evidence. See the [measurement reference](measurement-reference.md) for the exact definitions and examples.

## 7. Measurement plans

Open Advanced settings → Measurement plans to import a compatible local plan. Review its summary and choose **Use plan**; choose **Run imported plan** separately to start it. A plan carries its applicable exact profiles, groups, media constraints, schedule and limits. Clear the active plan to return to the saved ordinary configuration.

Controlled Standard measures complete segments; Quick uses bounded ranges and does not claim complete-segment delivery from a partial range. Controlled admission is applied after DNS. When a whole family-round cannot be admitted within the remaining request or byte allowance, it is deferred: its available DNS and job evidence is retained, but that round is not admitted for the affected measurement. There is no background queue or automatic resumption. Budget-cut and interrupted family-rounds remain evidence but are excluded from comparisons.

**Use last realised selection** reviews a compatible plan using the realised preview, rendition and sequences from the last applicable comparable round. **Export current configuration** is available for a compatible active Controlled plan with explicit profiles. Ordinary configurations and Current network DNS are not representable by this plan export. Plans contain configuration, not signed media URLs, credentials or private network addresses. Android does not support the Windows-only DNS screening, multiple-pathway, body-hashing, steering or external attribution plan options. See the applicable validation message rather than assuming compatibility.

## 8. Start a playback session

Open Playback. The setup provides Trailer, DNS service and Play in that order. The applicable network and advanced DNS configuration are available through the DNS service pages. Video and audio choices become available within the player after native track discovery. The initial trailer selection uses Random. Select a programme and then an available trailer manually, or use Random on the programme page. Explicit Random excludes the currently confirmed programme; an unsuccessful selection does not discard your previous confirmed choice. Ordinary playback of a trailer begins with Automatic video and native audio defaults, retaining applicable DNS and network requests. Within the current app process setup can retain its valid context; a new process does not restore an old playback session or persisted Playback setup.

A confirmed trailer is not a guarantee that all options remain available. Recheck options when appropriate. Artwork availability does not establish trailer or media availability. You can use **Watch on Apple TV** to open the programme in the supported official external app; that action is outside Presto's playback measurements and History. It neither starts a Presto session nor automatically changes the selected trailer. If an external handler is unavailable, Presto does not provide subscription content or a browser fallback.

## 9. Configure playback

Playback starts with Current network DNS. An ordinary named service confirms its exact compatible Active UDP IPv4 profile when the applicable network and DNS policy qualify it. If the default is missing, Legacy, pending or incompatible, the existing confirmed request remains. Advanced DNS configuration allows an exact supported profile. Selecting an already confirmed service preserves its exact profile, including an advanced choice. Playback uses one confirmed DNS service/profile, not a Benchmark ranking or simultaneous resolver comparison.

Automatic network selection qualifies the eligible default or sole physical connection. Explicit selection retains the connection identity while it remains eligible; loss or unresolved continuity requires explicit reselection. The applicable Private DNS and VPN rules must qualify the choice. DNS endpoint and actual media IP versions are distinct. A different material, DNS or network selection requires a new session, rather than silently changing the active session's measurement context.

Video quality starts with Media3 **Automatic** (ABR). The player adapts among its supported native tracks; this does not guarantee the highest resolution. During playback you can choose a supported video track or return to Automatic. Its declared bandwidth may include associated audio; it is not a measured bitrate or download speed. A missing identity or association remains Unknown.

Audio starts with the player's native default policy. A single reliably declared ordinary original language is passed as a language preference; ambiguous or missing declarations leave native defaults in effect. During playback you can select a supported discovered audio track or return to Automatic. Original and audio description labels require evidence. The choices and observed formats do not establish physical audio output.

Select **Play** when the trailer, network and DNS are ready. Ordinary admission does not require a preselected exact audio or video identity. Formal session establishment and the valid confirmation of Play define the start of the playback measurement. Earlier browsing and preparation do not count as start-up time. The app reports unresolved or incompatible configuration rather than inventing readiness.

## 10. Playback controls

On a phone, tap the video to show the controls. Use the centre buttons to play, pause or skip 10 seconds when seeking is available. Drag the timeline to seek, and use the icons beside the title for video, audio, subtitles and the HUD. Back, a tap outside the track sheet or a downward drag on its handle closes it. Diagnostic categories open below the video in portrait and beside it in landscape.

### Use the remote on a television

| Full-screen action | Result |
| --- | --- |
| OK | Toggle play/pause and show Controls. |
| Up | Show Controls without changing play/pause intent. |
| Down | Open Overview directly. |
| Short Left / Right | Seek back / forward 10 seconds, within valid media boundaries; show Controls. |
| Long Left / Right | Enter continuous seek preview, without also issuing a short seek. |
| Back | End the session when the full-screen player owns input. |

In Controls, the timeline is the navigation hub. Up moves to an available Video quality, Audio track or HUD control; Down moves to the diagnostic entries. Disabled choices are skipped. Move between entries using Left/Right and open the focused diagnostic with Down or OK. The timeline retains its play/pause and seek actions. Only the applicable active layer receives remote input; a single press does not repeat its action in the newly opened layer.

In a continuous seek preview, the main presentation stays at its original position whilst the candidate advances. Release the initial held key to retain the preview; separate Left/Right presses change the direction or speed level. OK commits, Back cancels. A reached media boundary follows the approved automatic commit behaviour. This is a candidate position, not repeated actual seeks or a change in the decoder's playback speed. A valid timeline is required; unavailable position or duration is not fabricated. The first release does not promise preview thumbnails. A seek retains the previous play/pause intent, including a paused end-point seek; an actual end caused directly by a committed end-point seek is Skipped to end, not natural completion.

During playback, open Video quality or Audio track to review supported native choices, including Automatic. Focus movement is not selection; OK confirms, Back cancels the unconfirmed choice. The check mark represents the confirmed request, whereas Diagnostics reflects the effective media. A new request may take effect later. The session, other selection and playback intent remain intact. A recoverable selection failure allows keeping the previous choice only if it can actually be restored, or choosing a valid alternative. An unrecoverable error follows the report path. Do not assume a Back action always restores an unavailable previous choice.

## 11. Diagnostics and HUD

Overview shows Video quality, Video bitrate, Download speed and Buffer. Video shows Resolution, Video format, Declared bandwidth and Dropped frames. Audio shows Audio track, Audio format, Audio bitrate and Output mode. Network shows DNS service, CDN provider and Media connection. Events shows the eligible playback events, newest first.

To switch a diagnostic page, collapse the expanded page with Up or Back (Up from an Events card first returns to its tab), move Left/Right on the Controls diagnostic entries, and press Down or OK to expand another. Ordinary metric cards are read-only. Events opens at the latest four cards or fewer, with Left/Right moving between available cards; Back collapses it. There is no second-level event action. Reopen Events to return to the latest cards after moving to its tab. Opening Diagnostics does not pause playback.

HUD is a separate read-only display, off at the start of a new session, toggled using its Controls button. Its corresponding video, audio, bitrate, speed, buffer and drop observations use the same shared evidence as Diagnostics. The HUD does not itself receive remote input or automatically hide within its applicable session presentation. Modal and terminal presentation rules still apply.

Ordinary Controls and expanded Diagnostics can hide after 10 seconds of applicable inactivity, including whilst deliberately paused. In an otherwise uninterrupted initial start-up, Controls hide after the special two-second period following the first normal playback; user interaction or genuine rebuffering cancels that special eligibility. Selectors, continuous seek preview and recovery dialogues are protected from automatic hiding. Genuine waiting can protect or reveal the applicable Controls; background loading or low Buffer alone does not establish a stall. Passive measurement updates do not reset the interaction timer. Hiding a diagnostic page does not reset the underlying evidence. No separate measurement requests are made for passive metrics; optional online location lookup has its own conditions.

## 12. End playback and review the report

Natural completion, deliberate stop and a committed seek that directly ends playback lead to the appropriate report. Close ordinary overlay layers before using full-screen Back to stop; fatal and recoverable dialogues have their own actions. Presto has no background playback service. An external condition that actually terminates a session can produce Interrupted, but a temporary overlay or focus loss is not necessarily termination. A forced process stop or crash does not guarantee recovery or report creation.

A confirmed fatal error seals the Failed result; **View Report** or Back opens that report, and **Try Again** starts a new session where applicable. Current-report **Replay** uses the same locked material and last confirmed requested configuration, subject to fresh validation, and begins at the start of the trailer with independent measurements. It does not restore an old player, reuse an old CDN choice or automatically substitute material or quality. Replay may be unavailable when a required choice is known to be invalid. **Back to Setup** returns with the applicable confirmed requests, without automatically playing. Reading a current report does not extend the measured session. See §§15–17 for saving and historical access.

## 13. Understand network and location information

Network Diagnostics is local and read-only. It shows the Android default physical network where visible, otherwise the sole visible physical candidate where appropriate; ambiguous connections remain ambiguous. Network details can show link addresses and prefixes, configured DNS, Private DNS and routes. Private DNS status and optional hostname depend on Android API availability (Android 9 or later); route type information requires Android 13 or later. Address assignment and route configuration do not prove Internet reachability. Configured DNS does not identify the actual recursive resolver; VPN observations cover only information visible to the app. No public IP or location lookup is performed here.

Playback Network describes the latest qualifying actual video delivery observation, rather than an arbitrary DNS answer or recommended Pathway. The confirmed DNS service and its associated resolution evidence, the CDN provider and location, and the actual remote connection must remain correctly associated. The remote peer is not your own IP address. When download activity stops the latest valid observation can remain visible, even if its connection has closed.

CDN provider attribution and location attribution are separate. A CDN service can operate on another network operator's infrastructure; a Pathway, ASN or IP registration alone does not establish the delivery provider. Supported provider names are Apple, Fastly and Akamai when sufficient evidence exists. Native delivery POP information has priority over optional IP location estimates. Neither is independent verification of the physical server's position. Unknown information is not an error in itself. A closer geographic location does not necessarily mean better performance.

## 14. Optional online CDN location lookup

Online CDN location lookup is off by default. It uses FreeIPAPI to estimate eligible actual CDN server locations only when permitted and needed during an active foreground playback session. It is intended for users aged 18 or over and requires separate explicit consent. On shared devices it should only be enabled and used by eligible adults. Declining does not affect other Presto features; your decision is remembered. Manage permission through Settings → Privacy. Enabling alone does not trigger a lookup. Lookup does not depend on Diagnostics being open. The independent Network Diagnostics page, HUD or History access does not independently trigger lookup.

FreeIPAPI receives the CDN server's IP address and can also see your public IP address, request time and other necessary connection and request information. Its free servers are in Europe; request information may be processed outside your country or region. It may retain request logs without a published fixed retention period. Read the complete consent notice and Privacy Policy before agreeing.

Up to 256 successful local lookup results can be reused for up to 24 hours from their original lookup, including across restarts. Expiry does not cause automatic refresh. An eligible estimate is not a verified physical location or a lookup of your own location. Known unsuitable targets, such as known Anycast, proxies or private addresses, are excluded. Credible unresolved native location conflicts remain unknown rather than being masked by online estimates.

Turning this off clears the local lookup cache and removes online location estimates. Other Presto features are unaffected. Independent native locations remain. Withdrawal does not automatically delete records already held by FreeIPAPI. Saved playback reports never contain third-party online location estimates or their derived copies. See §§16–17 and the measurement reference for the difference between current and historical evidence.

## 15. Use Benchmark History and export reports

Open History and choose Benchmark or Playback using Left/Right and OK; Down enters the selected list. The first entry in a new app process defaults to Benchmark; the categories maintain their separate in-process selections and browsing positions. Records are grouped by local date, newest first. Select a Benchmark record and choose **View full results** to inspect saved results, comparisons, service and technical evidence. The results describe the original run, not current conditions.

**Test again with the same settings** in current results repeats the applicable configuration with fresh discovery. Historical Ordinary retesting requires the stored original configuration, exact profiles and exactly one eligible connection of the recorded transport type; confirm that it is the original network. It does not replace your ordinary preferences. Controlled retesting requires a compatible embedded plan, applicable saved limits and a matching available connection. Shared-budget reports without the original ledger association cannot be retested from History. Older Ordinary records without the original configuration remain viewable and exportable where readable. A new run may use different media objects and routes.

To use a measured DNS service in Clash Meta for Android, open its service details from Benchmark Results or full Benchmark History results and choose **Export to Clash Meta**. Confirm the measured UDP or TCP endpoint and review the separate all-traffic DIRECT configuration in Clash Meta before saving and enabling it. The proposed name follows the app language. Current network DNS, DoH and DoT cannot be exported.

To export, choose **Export report** from current results or History, select the type, review any additional warning, choose the save location and check the actual success message. Export creates a separate file; the private original remains.

**Redacted report** (default):

Removes local source IP addresses and private network identifiers. Retains DNS addresses, which may include local network addresses, public CDN IP addresses and precise measurement timestamps.

Redacted reports are not necessarily anonymous. Review the report before sharing it.

**Full technical report:**

Retains more detailed measurement evidence and may contain private network information.

Before continuing, Presto displays the additional warning:

This report may contain local IP addresses, network identifiers and precise measurement timestamps. These details may reveal information about your network or allow indirect identification when combined with other information.

Review the report carefully before sharing it, particularly when publishing it publicly.

Choose **Choose save location** in Save location to open the Android document picker. USB may be offered by the document provider. On Android 10 and later **Save to Downloads** is an explicit alternative, using `Download/Presto/Reports/` for reports and `Download/Presto/Plans/` for plans. Android 8 and 9 use the picker only. If the picker is unavailable or returns no usable destination, the original record remains. A successful export reports its actual filename and available location, which need not be an ordinary filesystem path. File selection or starting a write is not proof of success.

Redacted and full reports normally end in `.redacted.json` and `.presto.json` respectively. The full portable report is not the private History record or its private retest configuration. Exporting a report does not create a reusable measurement plan. The Windows CLI processes its supported portable formats independently.

## 16. Playback History and saving

A Playback Report describes one terminated session, with outcome, start-up, rebuffering count and duration, dropped frames, eligible last observed media and network evidence, and recorded events. Last observed does not mean the exact terminal state or whole-session format. The terminal media position does not represent total viewing time or proportion viewed. The report has no final Download speed or Buffer metric.

Eligible formally established sessions with successfully sealed reports are saved automatically, irrespective of viewing duration or whether the first frame was presented. Completed, Stopped, Skipped to end, Failed and Interrupted can all qualify. Setup alone, unsealed attempts and reconstructed crash sessions do not qualify. Saving is independent of current report display and resource release. There is no Save button. Only a successful commit enters History, at most once per session. Process termination before commit can lose the record.

If saving fails, the current report can remain available with **Report not saved to history** and **Retry saving**. This attempts the same privacy-limited snapshot with the same session identity; it does not replay, recalculate or perform a new lookup. There is no indefinite background retry or cross-process retry, and the retry action is lost when the applicable current report context is lost. A successful playback may have an unsuccessful save, and a Failed session can be successfully saved. These outcomes are independent.

Choose Playback in History. The summary includes the programme, trailer, termination date/time, Outcome, start-up and rebuffering events, rebuffering duration, dropped frames, last observed video/audio, DNS and associated CDN provider/location evidence. Choose **View report**. It opens the saved report offline, without starting a new session, accessing the player, refreshing measurements or looking up location. **Back to History** returns to the applicable selection. Historical reports do not provide Replay or Back to Setup. Official Apple TV app viewing is not part of this history.

## 17. Manage retained data and privacy

Current reports can display lawful, correctly associated online location estimates obtained before termination whilst still valid. They are removed on expiry or withdrawal. Persistent reports exclude all third-party estimates, derivatives and cache references, whilst retaining eligible independently evidenced native locations and provider/delivery facts. Therefore the corresponding historical report may display Location unknown, or fewer distinct provider/location combinations. This is intentional, not evidence of a failed save. History never queries or reads the lookup cache to backfill locations.

Use Delete record or the applicable category clearing action and confirm the deletion. Clear playback history affects only Playback records, including the applicable earlier sealed records awaiting saving; older pending operations must not resurrect deleted records. New sessions sealed afterwards may save normally. Benchmark deletion removes its applicable private retest configuration as well. Clearing either category does not clear the other, plans, independent budget records, preferences, Artwork data, online lookup permission or its cache. Exported copies are independent and must be managed at their destinations. A historical report whose record is deleted becomes invalid; a still-valid current report need not close. Deletion does not promise physical erasure of all storage remnants.

Saved reports remain local and are not automatically uploaded or synchronised. There is no arbitrary Playback record TTL or count eviction. Private storage is not an independent backup or a promise of separate application-level encryption. Presto configures exclusion from supported Android backup and transfer mechanisms, but cannot guarantee all manufacturers' behaviour. Data loss, uninstalling or resetting the device may lose local records. Damaged, unreadable or unsupported records can remain visible with the applicable limitation until explicitly deleted; other valid records are not replaced or reconstructed from network services.

Playback reports are for local viewing and management only: no export, share, copy, historical replay, search, filter or batch selection is provided. Review any information you choose to capture or share yourself. Prefer reviewed redacted benchmark reports when their evidence is sufficient. Do not publish signed URLs, credentials or unnecessary private network details.

## 18. Troubleshooting Benchmark

| Problem | What to check |
| --- | --- |
| Test cannot start | Confirm at least one valid DNS selection, eligible network, VPN-free status and applicable advanced configuration. Follow the actual app message. |
| DNS lookup fails | Inspect the actual lookup outcome. Endpoint availability, protocol compatibility, policy and network conditions can contribute; do not assume a provider-wide failure. |
| IPv6 result missing | Check the endpoint and media family separately. Assigned IPv6 does not prove reachability; IPv4 is not substituted for IPv6. |
| Test incomplete | Review cancellation, interruption, per-object failure, budget admission and retained evidence. Deferred family-rounds do not automatically resume. |
| Provisional or Unranked | Review successful transfers and comparable rounds. Quick is provisional; a missing rank is not a measured zero. |
| Highest speed is not first | Standard ranks on-time delivery before download success and the delivery ratio statistic. |
| Historical retest unavailable | Required saved configuration, matching connection, plan or budget association may be missing. Viewing and export may still be available. |
| File picker unavailable | If offered, explicitly select Save to Downloads. Returning without a location or cancelling does not delete the original report. |

## 19. Troubleshooting Playback and Network

| Problem | What to check |
| --- | --- |
| Trailer unavailable or preparation fails | Choose another available trailer or explicitly use Random. A failed choice does not silently replace the confirmed material. |
| Play unavailable | Review trailer readiness and the required network and DNS configuration. Selecting a trailer alone does not establish readiness. |
| Expected resolution or audio format missing | The trailer, declarations and player/device compatibility determine options. Device support alone does not establish selectable media. |
| Automatic quality changes | ABR can change the effective rendition; consult Diagnostics and Events. |
| Fixed quality struggles | Explicitly choose another compatible rendition or Automatic if desired. Presto does not silently downgrade. |
| Requested quality or track not yet observed | Request, application and effective input are separate. Observe actual transition or recovery feedback. |
| Collecting data | Three qualifying complete distinct segments of the current effective identity are required for the corresponding bitrate. |
| 0.0 Mbps whilst playback continues | The player may have buffered media. Valid zero delivery is not proof of failure or a stall. |
| Dolby Vision or Atmos not shown by equipment | Input evidence and player output mode do not establish final physical presentation. |
| Playback fails | Review the actual message and available report; Try Again creates a new attempt. A successful retry does not change the previous outcome. |
| Watch on Apple TV unavailable | A supported external handler is required; no subscription-content fallback is provided. |
| DNS/connection addresses differ | DNS answers, configured addresses, endpoint family and actual peer are distinct. |
| CDN provider or location unknown | Insufficient or conflicting evidence is valid. Optional lookup does not guarantee a location. |
| Online location disappeared | It may have expired, been withdrawn or been excluded from historical storage. |
| Closer CDN appears slower | Routing, congestion, caching and service conditions matter; geography is not a performance ranking. |
| Playback report missing | Check that a formal session was sealed and saved. Use Retry saving only if the current report offers it. |

## 20. Before requesting technical help

Record the actual installed version, device and Android version, affected feature, action attempted, expected result and observed message or behaviour. Distinguish a reproducible issue from a single occurrence. Include relevant settings and measurement coverage, not unnecessary private information. Where a Benchmark report helps, review the redacted export first. No dedicated feedback entry, automatic support upload or Playback report export is implied. Presto helps explain observations; it cannot guarantee diagnosis of every upstream network or physical playback issue.
