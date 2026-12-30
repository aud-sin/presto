import groovy.json.JsonSlurper
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
}

val policySources = rootProject.layout.projectDirectory.dir("privacy")

androidComponents.onVariants { variant ->
    val variantName = variant.name.replaceFirstChar(Char::uppercaseChar)
    val bundlePolicy = tasks.register<BundlePrivacyPolicy>("bundle${variantName}PrivacyPolicy") {
        sourceDirectory.set(policySources)
        formalDistribution.set(variant.buildType != "debug")
        outputDirectory.set(layout.buildDirectory.dir("generated/privacy/${variant.name}"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(bundlePolicy, BundlePrivacyPolicy::outputDirectory)
}

val verifyPrivacyPolicyGuard by tasks.registering {
    val files = BundlePrivacyPolicy.names.map { policySources.file(it).asFile }
    inputs.files(files)
    doLast {
        BundlePrivacyPolicy.validate(files.associate { it.name to it.readText() }, false)
        val chapters = (1..9).joinToString("\n") { "## $it. Fixture\nText\n" }
        val draft = """{"policy_version":"1.0","effective_date":null,"status":"draft"}"""
        val source = mapOf(
            "metadata.json" to draft,
            "PRIVACY.md" to "# Fixture\n**Policy version:** 1.0\n**Effective date:** [To be confirmed before release]\n$chapters",
            "PRIVACY.zh-CN.md" to "# Fixture\n**政策版本：** 1.0\n**生效日期：** [正式发行前确定]\n$chapters",
        )
        fun blocked(values: Map<String, String>, message: String) {
            val failure = runCatching { BundlePrivacyPolicy.validate(values, true) }.exceptionOrNull()
            check(failure is IllegalArgumentException && failure.message?.contains(message) == true)
        }
        BundlePrivacyPolicy.validate(source, false)
        blocked(source, "must be effective")
        val effective = draft.replace("\"draft\"", "\"effective\"")
        blocked(source + ("metadata.json" to effective), "valid ISO effective date")
        blocked(source + ("metadata.json" to effective.replace("null", "\"2099-02-30\"")), "valid ISO effective date")
        val dated = effective.replace("null", "\"2099-01-15\"")
        blocked(source + ("metadata.json" to dated), "contains an unresolved placeholder")
        val fixture = source + mapOf(
            "metadata.json" to dated,
            "PRIVACY.md" to source.getValue("PRIVACY.md").replace("[To be confirmed before release]", "15 January 2099")
                .replace("[Public contact details to be confirmed before release]", "privacy@example.invalid"),
            "PRIVACY.zh-CN.md" to source.getValue("PRIVACY.zh-CN.md").replace("[正式发行前确定]", "2099年1月15日")
                .replace("[公开联系方式将在正式发行前确定]", "privacy@example.invalid"),
        )
        BundlePrivacyPolicy.validate(fixture, true)
        blocked(fixture + ("PRIVACY.zh-CN.md" to fixture.getValue("PRIVACY.zh-CN.md")
            .replace("2099年1月15日", "2099年1月16日")), "effective date differs")
    }
}

tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }.configureEach {
    dependsOn(verifyPrivacyPolicyGuard, "bundleDebugPrivacyPolicy")
    val generated = layout.buildDirectory.dir("generated/privacy/debug/privacy").get().asFile
    inputs.dir(generated).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("presto.policy.sources", policySources.asFile.absolutePath)
    systemProperty("presto.policy.generated", generated.absolutePath)
}

abstract class BundlePrivacyPolicy : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty

    @get:Input
    abstract val formalDistribution: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun bundle() {
        val source = sourceDirectory.get().asFile
        val values = names.associateWith { source.resolve(it).readText() }
        validate(values, formalDistribution.get())
        val output = outputDirectory.get().asFile.resolve("privacy")
        output.mkdirs()
        for (name in names) source.resolve(name).copyTo(output.resolve(name), overwrite = true)
    }

    companion object {
        val names = listOf("PRIVACY.md", "PRIVACY.zh-CN.md", "metadata.json")
        private val heading = Regex("""(?m)^## ([0-9]+)\. \S.*$""")
        private val placeholder = Regex("""\[(?:To be confirmed before release|Public contact details to be confirmed before release|正式发行前确定|公开联系方式将在正式发行前确定)\]""",
            RegexOption.IGNORE_CASE)

        fun validate(source: Map<String, String>, formal: Boolean) {
            val metadata = JsonSlurper().parseText(source.getValue("metadata.json")) as Map<*, *>
            val version = metadata["policy_version"] as? String
            val status = metadata["status"]
            val rawDate = metadata["effective_date"]
            require(metadata.keys == setOf("policy_version", "status", "effective_date"))
            require(version != null && version.matches(Regex("""[0-9]+\.[0-9]+"""))) { "Invalid policy version." }
            require(status == "draft" || status == "effective") { "Invalid policy status." }
            require(!formal || status == "effective") { "The privacy policy must be effective for formal distribution." }
            val date = if (status == "draft") {
                require(rawDate == null) { "The draft must have an unset effective date." }
                null
            } else {
                val iso = (rawDate as? String)?.takeIf { it.matches(Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")) }
                requireNotNull(iso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }) {
                    "The effective privacy policy requires a valid ISO effective date."
                }
            }
            for ((index, name) in names.take(2).withIndex()) {
                val body = source.getValue(name)
                val english = index == 0
                val headings = heading.findAll(body).toList()
                require(headings.map { it.groupValues[1] } == (1..9).map(Int::toString)) { "Invalid chapter order in $name." }
                require(headings.withIndex().all { (i, match) ->
                    body.substring(match.range.last + 1, headings.getOrNull(i + 1)?.range?.first ?: body.length).isNotBlank()
                }) { "Empty policy chapter in $name." }
                require(status == "draft" || !placeholder.containsMatchIn(body)) { "$name contains an unresolved placeholder." }
                val dateText = date?.format(DateTimeFormatter.ofPattern(if (english) "d MMMM uuuu" else "uuuu年M月d日",
                    if (english) Locale.UK else Locale.SIMPLIFIED_CHINESE))
                    ?: if (english) "[To be confirmed before release]" else "[正式发行前确定]"
                val versionLabel = if (english) "**Policy version:**" else "**政策版本：**"
                val dateLabel = if (english) "**Effective date:**" else "**生效日期：**"
                val header = body.substring(0, headings.first().range.first).lineSequence().map(String::trimEnd).toList()
                require(header.filter { it.startsWith(versionLabel) } == listOf("$versionLabel $version")) {
                    "The policy version differs from shared metadata in $name."
                }
                require(header.filter { it.startsWith(dateLabel) } == listOf("$dateLabel $dateText")) {
                    "The effective date differs from shared metadata in $name."
                }
            }
        }
    }
}

android {
    namespace = "io.github.aud_sin.presto.tv"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "io.github.aud_sin.presto.tv"
        minSdk = 26
        targetSdk = 36
        manifestPlaceholders["prestoLabel"] = "Presto"
        versionCode = 8
        versionName = "0.2.6"
        buildConfigField("boolean", "PLAYBACK_ARTWORK", "false")
        buildConfigField("boolean", "GEO_IP_QUALIFICATION", "false")
    }

    buildTypes.named("debug") {
        // Optional, separate data directory and provider authority for design reviews.
        if (providers.gradleProperty("prestoPhonePreview").orNull == "true") {
            applicationIdSuffix = ".phonepreview"
            versionNameSuffix = "-phone-preview"
            manifestPlaceholders["prestoLabel"] = "Presto Preview"
        }
        val artworkEnabled = providers.gradleProperty("prestoPrivateArtwork").orNull == "true"
        buildConfigField("boolean", "PLAYBACK_ARTWORK", artworkEnabled.toString())
        val geoIpQualification = providers.gradleProperty("prestoGeoIpQualification").orNull == "true"
        buildConfigField("boolean", "GEO_IP_QUALIFICATION", geoIpQualification.toString())
    }

    buildTypes.named("release") {
        buildConfigField("boolean", "PLAYBACK_ARTWORK", "true")
    }

    buildFeatures.compose = true
    buildFeatures.buildConfig = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions.unitTests.all { test ->
        if (test.name == "testDebugUnitTest") {
            val licences = project.file("src/main/res/raw/third_party_licences.txt")
            val resources = project.file("src/main/res")
            val settingsStrings = listOf("values", "values-zh-rCN").map { resources.resolve("$it/strings.xml") }
            val runtime = configurations.getByName("debugRuntimeClasspath").incoming.artifacts.resolvedArtifacts.map { artifacts ->
                artifacts.map { it.id.componentIdentifier.displayName }.toSortedSet().joinToString(",")
            }
            test.inputs.file(licences).withPathSensitivity(PathSensitivity.RELATIVE)
            test.inputs.property("runtimeLicenceCoordinates", runtime)
            test.systemProperty("presto.licences", licences.absolutePath)
            test.inputs.files(settingsStrings).withPathSensitivity(PathSensitivity.RELATIVE)
            test.systemProperty("presto.settings.resources", resources.absolutePath)
            test.jvmArgumentProviders.add(CommandLineArgumentProvider {
                listOf("-Dpresto.runtimeLicenceCoordinates=${runtime.get()}")
            })
        }
        val fixture = rootProject.file("../tests/fixtures/v020-contract.json")
        test.inputs.file(fixture).withPathSensitivity(PathSensitivity.RELATIVE)
        test.systemProperty("presto.contract.fixture", fixture.absolutePath)
        val catalogues = rootProject.file("../src/presto/data")
        test.inputs.dir(catalogues).withPathSensitivity(PathSensitivity.RELATIVE)
        test.systemProperty("presto.catalogues", catalogues.absolutePath)
        val dnsCatalogue = project.file("src/main/assets/dns/catalogue.json")
        test.inputs.file(dnsCatalogue).withPathSensitivity(PathSensitivity.RELATIVE)
        test.systemProperty("presto.dnsCatalogue", dnsCatalogue.absolutePath)
        val programmeCatalogue = project.file("src/main/assets/programmes.json")
        test.inputs.file(programmeCatalogue).withPathSensitivity(PathSensitivity.RELATIVE)
        test.systemProperty("presto.programmeCatalogue", programmeCatalogue.absolutePath)
        val previewCatalogue = project.file("src/main/assets/previews.json")
        test.inputs.file(previewCatalogue).withPathSensitivity(PathSensitivity.RELATIVE)
        test.systemProperty("presto.previewCatalogue", previewCatalogue.absolutePath)
        val popMappings = project.file("src/main/assets/cdn")
        test.inputs.dir(popMappings).withPathSensitivity(PathSensitivity.RELATIVE)
        test.systemProperty("presto.popMappings", popMappings.absolutePath)
        val reports = layout.buildDirectory.dir("offline-benchmark-reports").get().asFile
        test.outputs.dir(reports)
        test.systemProperty("presto.offline.reports", reports.absolutePath)
        val plan = layout.buildDirectory.file("offline-measurement-plan.presto.json").get().asFile
        test.outputs.file(plan)
        test.systemProperty("presto.offline.plan", plan.absolutePath)
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.05.00"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("dnsjava:dnsjava:3.6.4")

    val media3Version = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-ui-compose:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    val localSqlite = providers.gradleProperty("prestoSqliteJdbcJar").orNull
    testImplementation(if (localSqlite == null) "org.xerial:sqlite-jdbc:3.43.0.0" else files(localSqlite))
}
