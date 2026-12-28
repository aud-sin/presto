# Presto for Android

Presto for Android v0.2.5 provides Benchmark, Playback, History, Network Diagnostics and Settings in one native APK for phones and televisions. The Android app and Windows CLI have independent runtimes, versions and builds.

## Phone controls (v0.2.5)

Use the bottom navigation bar to switch screens. In Playback, tap the video to show controls, seek on the timeline, and use the icons beside the title to choose supported tracks or toggle the HUD. Playback diagnostics appear below the video in portrait and beside it in landscape. Benchmark and Playback History open saved records in separate detail pages.

## Clash Meta configuration export (v0.2.2)

Open a DNS result in Benchmark Results or Benchmark History and select
**Export to Clash Meta**. The configuration uses the measured UDP or TCP
DNS profile and its IPv4 or IPv6 endpoint. The suggested name follows the
app language. Review and save the separate DIRECT configuration in Clash
Meta for Android, then enable it when needed. Export is available for ordinary
DNS profiles; Current network DNS, DoH and DoT are unavailable for export.

## HDR diagnostics (v0.2.1)

Playback Diagnostics and Reports identify the effective media dynamic range,
with applicable Dolby Vision profiles in Reports. Video quality events include
established dynamic range changes.

## Build and test

Use JDK 17 or later within Gradle 8.13's supported range, Android SDK Platform 36 and Build Tools 36.1.0. Android Studio's bundled JDK 21 is suitable. Set `ANDROID_HOME` to the SDK directory for the current shell or open `android/` in Android Studio. Android Studio can generate the ignored `local.properties` file.

Run the following from the repository root in PowerShell.

```powershell
Set-Location android
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

The APK is `android/app/build/outputs/apk/debug/app-debug.apk` relative to the repository root. The JUnit XML and HTML results are under `android/app/build/test-results/testDebugUnitTest/` and `android/app/build/reports/tests/testDebugUnitTest/`. The tests read `tests/fixtures/v020-contract.json` from the checkout. Gradle may need access to its distribution and dependency repositories to populate the build cache. The tests themselves require no network. With dependencies cached, add `--offline` to the command.

The ledger tests use temporary SQLite databases and the same SQL as the app. The JVM test task uses SQLite JDBC. For an offline build with an existing driver JAR, pass `-PprestoSqliteJdbcJar=PATH` to Gradle. The APK uses Android's system SQLite.

## Installation

Use the signed APK from [GitHub Releases](https://github.com/aud-sin/presto/releases) for ordinary use. Android 8.0 (API 26) or later is required. See the [user guide](../docs/user-guide.md), [measurement reference](../docs/measurement-reference.md) and [Privacy Policy](privacy/PRIVACY.md).

## Third-party licences

The [bundled licence resource](app/src/main/res/raw/third_party_licences.txt) contains applicable runtime dependency notices and licence texts, including the Kotlin standard library third-party terms and the OkHttp Public Suffix List under MPL 2.0. The version-specific disclosures below accompany that resource.

| Object | Version-specific material |
| --- | --- |
| `com.squareup.okio:okio-jvm:3.16.4` | The tagged README attributes `Copyright 2013 Square, Inc.`. The sources JAR corroborates the separate common `Buffer.kt` source header. The APK includes the project attribution and shared Apache-2.0 text. [Tagged README](https://github.com/square/okio/blob/parent-3.16.4/README.md) |
| `org.jetbrains:annotations:23.0.0` | The APK includes the tagged root licence's `Copyright 2000-2016 JetBrains s.r.o.` and the separate `NotNull.java` header's `Copyright 2000-2021 JetBrains s.r.o.`, confirmed in the sources JAR. The full Apache-2.0 text is shared. [Tagged licence](https://github.com/JetBrains/java-annotations/blob/23.0.0/LICENSE.txt) |
| `org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.7.3` | The historical ZIP has the root Apache-2.0 licence and two files under `license/`. The APK includes `license/LICENSE.txt` and the applicable project-wide `license/NOTICE.txt` verbatim, the shared Apache-2.0 text and the separate `KSerializer.kt` attribution. That source file matches the sources JAR byte for byte. [Tagged licence directory](https://github.com/Kotlin/kotlinx.serialization/tree/v1.7.3/license) |
| `com.squareup.okhttp3:okhttp-android:5.3.2` | The supplied AAR matches the Gradle cache byte for byte. The historical PSL input regenerates its `assets/PublicSuffixDatabase.list` and the final APK entry byte for byte. The APK includes the version-specific source-access notice and complete MPL-2.0 text. [Historical PSL source](https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat) |

The PSL source identifies snapshot `2024-11-26_09-06-27_UTC` and upstream commit `bf32ba1ae6228a185ebf297d636f1c6541149c45`. [Tagged generator](https://github.com/square/okhttp/blob/parent-5.3.2/okhttp/src/jvmTest/kotlin/okhttp3/internal/publicsuffix/PublicSuffixListGenerator.kt)
