@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

buildscript {
    // Plugins have a separate classpath, so the runtime dependency rules below do not protect it.
    val catalog = file("gradle/libs.versions.toml").readText()
    val jacksonVersion = Regex("(?m)^jackson = \"([^\"]+)\"").find(catalog)!!.groupValues[1]
    configurations.named("classpath") {
        resolutionStrategy.eachDependency {
            if (requested.group == "com.fasterxml.jackson.core" && requested.name == "jackson-core") {
                useVersion(jacksonVersion)
                because("Patch Jackson core in the Gradle plugins as well as application dependencies")
            }
        }
    }
}

plugins {
    // Declare Kotlin plugin here so its types (e.g., KotlinCompile) are available in this build script.
    // We use 'apply false' because we're configuring Kotlin tasks in subprojects, not applying the plugin to the root.
    // The plugin version is resolved from settings.gradle.kts where it's already declared.
    kotlin("jvm") apply false
    // KMP plugin declared with apply false so multiplatform subprojects can alias it without
    // re-stating the version (the plugin is already on the classpath via kotlin("jvm") apply false above).
    alias(libs.plugins.kotlin.multiplatform) apply false
    id("org.jlleitschuh.gradle.ktlint")
    alias(libs.plugins.kover)
    alias(libs.plugins.cyclonedx)
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.dokka.javadoc) apply false
}

// Configure common settings for all projects (root + all subprojects).
// This includes repository configuration and project metadata (group/version).
allprojects {
    repositories {
        mavenCentral()
    }
    group = "org.trustweave"
    version = "0.7.0"
    tasks.withType<org.cyclonedx.gradle.CyclonedxDirectTask>().configureEach {
        includeConfigs = listOf("(?i).*runtimeClasspath", "(?i).*compileClasspath")
        skipConfigs = listOf("(?i).*test.*")
    }
}

// Dokka renders the Kotlin API into the published -javadoc jars. Running it over every module costs
// minutes, so it is on for publication (any requested task whose name contains "publish") and
// otherwise opt-in with -Ptrustweave.dokka=true; ordinary builds keep the cheap, empty javadoc jar.
val dokkaJavadoc =
    (findProperty("trustweave.dokka") as? String)?.equals("true", ignoreCase = true) == true ||
        gradle.startParameter.taskNames.any { it.substringAfterLast(':').contains("publish", ignoreCase = true) }

// Multi-module Dokka HTML API reference for core GA modules (published to trustweave.org/api/).
// Enabled on demand with -Ptrustweave.dokka=true or when invoking any dokka* task so regular
// builds stay fast.
val dokkaHtml =
    (findProperty("trustweave.dokka") as? String)?.equals("true", ignoreCase = true) == true ||
        gradle.startParameter.taskNames.any { it.substringAfterLast(':').contains("dokka", ignoreCase = true) }

val coreApiDocModules =
    setOf(
        ":common",
        ":trust",
        ":contract",
        ":observability",
        ":kms:kms-core",
        ":kms:plugins:inmemory",
        ":did:did-core",
        ":did:plugins:base",
        ":did:plugins:key",
        ":did:plugins:web",
        ":credentials:credential-api",
        ":wallet:wallet-core",
        ":anchors:anchor-core",
    )

if (dokkaHtml) {
    apply(plugin = "org.jetbrains.dokka")
    extensions.configure<org.jetbrains.dokka.gradle.DokkaExtension> {
        moduleName.set("TrustWeave SDK")
        val customOut = (findProperty("trustweave.dokkaOutputDir") as? String)?.takeIf { it.isNotBlank() }
        dokkaPublications.named("html") {
            if (customOut != null) {
                outputDirectory.set(file(customOut))
            } else {
                outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
            }
        }
    }
}

// Read here, not inside subprojects {}: there `libs` would resolve against each subproject.
val kotlinVersion = libs.versions.kotlin.get()
val jackson2Version = libs.versions.jackson.get()
val jacksonAnnotationsVersion = libs.versions.jacksonAnnotations.get()
val jackson3Version = libs.versions.jackson3.get()
val bouncyCastleVersion = libs.versions.bouncycastle.get()
val bouncyCastleLtsVersion = libs.versions.bclts.get()
val netty41Version = libs.versions.netty41.get()
val netty42Version = libs.versions.netty42.get()
val vertx45Version = libs.versions.vertx45.get()
val msgpackVersion = libs.versions.msgpack.get()
val protobuf3Version = libs.versions.protobuf3.get()
val gsonVersion = libs.versions.gson.get()

// Modules built and tested in CI but deliberately excluded from Maven Central publication.
// Mirror their produced binary JAR filenames in config/release-unpublished-jars.json so
// scripts/verify-staged-jars.py stays consistent with the staged repository.
val unpublishedModules =
    setOf(
        ":distribution:examples",
        ":distribution:conformance",
        ":kms:plugins:thales-luna",
        ":kms:plugins:utimaco",
        ":kms:plugins:entrust",
        ":kms:plugins:venafi",
        ":did:plugins:threebox",
        ":did:plugins:btcr",
        ":did:plugins:tezos",
        ":did:plugins:ens",
        ":anchors:plugins:starknet",
        ":credentials:plugins:bbs",
        ":credentials:plugins:platforms:salesforce",
        ":credentials:plugins:platforms:servicenow",
        ":signatures:pades",
    )

subprojects {

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.getByType<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension>().abiValidation()
        apply(plugin = "org.jetbrains.kotlinx.kover")
        rootProject.dependencies.add("kover", project)
        if (dokkaJavadoc) {
            apply(plugin = "org.jetbrains.dokka-javadoc")
        }
        if (dokkaHtml && project.path in coreApiDocModules) {
            apply(plugin = "org.jetbrains.dokka")
            extensions.configure<org.jetbrains.dokka.gradle.DokkaExtension> {
                moduleName.set(project.path.removePrefix(":").replace(":", "-"))
            }
            rootProject.dependencies.add("dokka", project)
        }
    }
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        extensions.getByType<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension>().abiValidation()
        apply(plugin = "org.jetbrains.kotlinx.kover")
        rootProject.dependencies.add("kover", project)
    }

    // Signing is mandatory for remote publication; local development publication stays usable.
    plugins.withId("maven-publish") {
        apply(plugin = "signing")
        val signingKey = providers.environmentVariable("TRUSTWEAVE_SIGNING_KEY")
        val signingPassword = providers.environmentVariable("TRUSTWEAVE_SIGNING_PASSWORD")
        val signing = extensions.getByType<org.gradle.plugins.signing.SigningExtension>()
        signing.isRequired = false
        if (signingKey.isPresent) {
            signing.useInMemoryPgpKeys(signingKey.get(), signingPassword.orNull)
        }
        extensions.getByType<org.gradle.api.publish.PublishingExtension>().publications.all {
            signing.sign(this)
            if (this is org.gradle.api.publish.maven.MavenPublication && tasks.findByName("cyclonedxDirectBom") != null) {
                val sbom = tasks.named<org.cyclonedx.gradle.CyclonedxDirectTask>("cyclonedxDirectBom")
                artifact(sbom.flatMap { it.jsonOutput }) {
                    classifier = "cyclonedx"
                    extension = "json"
                    builtBy(sbom)
                }
            }
        }
        // Multi-publication modules (e.g. KMP) share artifacts like the CycloneDX SBOM across
        // publications; ordering all publish tasks after all Sign tasks satisfies Gradle's
        // implicit-dependency validation.
        tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>().configureEach {
            mustRunAfter(tasks.withType<org.gradle.plugins.signing.Sign>())
        }
        tasks.withType<org.gradle.api.publish.maven.tasks.PublishToMavenRepository>().configureEach {
            doFirst {
                require(signingKey.isPresent) {
                    "Remote publication requires TRUSTWEAVE_SIGNING_KEY; use publishToMavenLocal for development."
                }
                if (repository.name == "central") {
                    require(providers.environmentVariable("TRUSTWEAVE_PUBLISH_USERNAME").isPresent) {
                        "Remote publication requires TRUSTWEAVE_PUBLISH_USERNAME and TRUSTWEAVE_PUBLISH_PASSWORD; " +
                            "use publishToMavenLocal for development."
                    }
                }
            }
        }
    }

    // Apply ktlint to every subproject so module Kotlin sources are actually linted.
    // The root project's plugins {} block above requests the plugin (and applies it to the root
    // project itself, e.g. for this file's own *.gradle.kts), which also resolves it onto this
    // script's classpath. That lets us reuse the same already-resolved plugin here via the legacy
    // `apply(plugin = ...)` form — mirroring how `maven-publish` is applied further below — without
    // re-declaring a version (already pinned in settings.gradle.kts' pluginManagement block).
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    // Baseline the pre-existing lint backlog instead of reformatting 86 modules in one pass (which
    // would blow up git blame and every in-flight branch). Violations recorded in each module's
    // config/ktlint/baseline.xml are treated as known/allowed; anything new must be clean.
    // This mirrors the plugin's own default convention for `baseline`
    // (projectDir/config/ktlint/baseline.xml) - set explicitly here so the location is documented
    // and doesn't silently change if the plugin's convention default ever changes.
    // Regenerate with: ./gradlew ktlintGenerateBaseline --max-workers 3
    extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        baseline.set(layout.projectDirectory.file("config/ktlint/baseline.xml"))
    }

    // Configure all subprojects to build into the root project's build directory.
    // This centralizes all build outputs under the project root for easier cleanup and organization.
    // Each subproject's build output will be in build/<project-path>/ (e.g., build/did/core/)
    //
    // Windows: language servers (Kotlin/Java) often lock JARs under the repo's build/, breaking clean/jar.
    // On Windows, use %LOCALAPPDATA%/TrustWeave/gradle-build/<rootName>/... instead (same layout, outside workspace).
    // Opt out: gradle.properties → trustweave.windowsInRepoBuild=true
    val centralizedRel = project.path.removePrefix(":").replace(":", "/")
    val isWindows = System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("windows")
    val windowsInRepo =
        (findProperty("trustweave.windowsInRepoBuild") as? String)?.equals("true", ignoreCase = true) == true
    val useWindowsExternalBuild = isWindows && !windowsInRepo
    layout.buildDirectory.set(
        if (useWindowsExternalBuild) {
            val localAppData =
                System.getenv("LOCALAPPDATA")
                    ?: System.getenv("USERPROFILE")
                    ?: System.getProperty("java.io.tmpdir")
            val external =
                File(
                    File(localAppData, "TrustWeave/gradle-build"),
                    "${rootProject.name}/$centralizedRel",
                ).absoluteFile
            objects.directoryProperty().fileValue(external)
        } else {
            rootProject.layout.buildDirectory.dir(centralizedRel)
        },
    )

    // Reproducible archives: the same sources must yield byte-identical jars, sources jars and zips, so the
    // published artifacts can be compared with (and attested against) an independent rebuild. Without these a
    // jar embeds file modification times and the order the filesystem lists entries in.
    tasks.withType<org.gradle.api.tasks.bundling.AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

    // Windows: IDE/antivirus often lock JARs under build/; Gradle fails on "Unable to delete file".
    // 1) Try delete, 2) rename aside in libs/, 3) move to TEMP — then the jar task can write a fresh file.
    tasks.withType<Jar>().configureEach {
        doFirst {
            val out = archiveFile.get().asFile
            if (!out.exists()) {
                return@doFirst
            }
            if (out.delete()) {
                return@doFirst
            }
            val bak = File(out.parentFile, "${out.name}.${System.nanoTime()}.bak")
            if (out.renameTo(bak)) {
                return@doFirst
            }
            val stashRoot =
                File(System.getProperty("java.io.tmpdir"), "trustweave-jar-replace-stash").apply { mkdirs() }
            val ext = out.extension
            val base = if (ext.isEmpty()) out.name else out.name.removeSuffix(".$ext")
            val dest = File(stashRoot, "$base-${System.nanoTime()}${if (ext.isEmpty()) "" else ".$ext"}")
            try {
                java.nio.file.Files.move(
                    out.toPath(),
                    dest.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                throw GradleException(
                    "Cannot replace locked JAR: ${out.absolutePath}. Close Cursor/IDE or reload the window. " +
                        "On Windows, outputs use %LOCALAPPDATA%\\TrustWeave\\gradle-build (remove trustweave.windowsInRepoBuild " +
                        "from gradle.properties if you set it to true), or delete the file, then rebuild.",
                )
            }
        }
    }

    // Windows: `clean` fails when IDE holds JARs. Evict locked files with retries before Gradle's Delete runs.
    afterEvaluate {
        tasks.findByName("clean")?.doFirst("trustweaveEvictLockedOutputsForClean") {
            LockedOutputEviction.evict(layout.buildDirectory.get().asFile)
        }
    }

    // Force consistent Kotlin stdlib version across all modules to avoid binary compatibility issues.
    // The version comes from the catalog so a Kotlin bump cannot leave the stdlib behind.
    configurations.all {
        resolutionStrategy {
            force("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:$kotlinVersion")
            // web3j 6 brings Jackson 3 (tools.jackson) transitively at 3.1.0, which carries known advisories.
            // Keep every Jackson 3 artifact (and its BOM) on one patched version.
            eachDependency {
                if (requested.group == "tools.jackson.core" ||
                    (requested.group == "tools.jackson" && requested.name == "jackson-bom")
                ) {
                    useVersion(jackson3Version)
                    because("Jackson 3.1.0 advisories GHSA-2m67-wjpj-xhg9, GHSA-5hh8-q8hv-fr38, GHSA-9fxm-vc8v-hj55, GHSA-rcqc-6cw3-h962")
                }
                // Third-party SDKs (Algorand, Azure, Google Cloud, Vert.x, web3j, bitcoinj, Cardano, walt.id) bring their own
                // Jackson 2 and Bouncy Castle releases, several with open advisories. One patched version per line.
                if (requested.group == "com.fasterxml.jackson" && requested.name == "jackson-bom") {
                    useVersion(jackson2Version)
                    because("Jackson 2 advisories GHSA-3pjw-73gf-8qr5, GHSA-72hv-8253-57qq, GHSA-7hhh-6rmp-j9qf and others")
                } else if (requested.group.startsWith("com.fasterxml.jackson.") &&
                    requested.group != "com.fasterxml.jackson.jaxrs"
                ) {
                    useVersion(
                        if (requested.name == "jackson-annotations") jacksonAnnotationsVersion else jackson2Version,
                    )
                    because("Jackson 2 advisories GHSA-3pjw-73gf-8qr5, GHSA-72hv-8253-57qq, GHSA-7hhh-6rmp-j9qf and others")
                }
                if (requested.group == "org.bouncycastle") {
                    when {
                        requested.name.endsWith("-lts8on") -> useVersion(bouncyCastleLtsVersion)
                        requested.name.endsWith("-jdk18on") ||
                            requested.name.endsWith("-jdk15to18") ||
                            requested.name == "bc-jdk18on-bom" -> useVersion(bouncyCastleVersion)
                    }
                    because("Bouncy Castle advisories GHSA-574f-3g2m-x479, GHSA-9pwp-9qqc-pr26, GHSA-c3fc-8qff-9hwx")
                }
                // Preserve each Netty release line while applying its security fixes.
                if (requested.group == "io.netty" && requested.version?.startsWith("4.1.") == true) {
                    useVersion(netty41Version)
                    because("Netty 4.1 security fixes through 4.1.139.Final, including GHSA-c4c3-7fpv-j4q5")
                }
                if (requested.group == "io.netty" && requested.version?.startsWith("4.2.") == true) {
                    useVersion(netty42Version)
                    because("Netty 4.2.12 advisories GHSA-558v-64gr-wgg4, GHSA-mj4r-2hfc-f8p6, GHSA-rwm7-x88c-3g2p")
                }
                if (requested.group == "io.vertx" &&
                    requested.name == "vertx-core" &&
                    requested.version?.startsWith("4.5.") == true
                ) {
                    useVersion(vertx45Version)
                    because("Vert.x 4.5 advisories GHSA-3g76-f9xq-8vp6 (CVE-2026-6860) and GHSA-cphf-4846-3xx9 (CVE-2026-1002)")
                }
                if (requested.group == "org.msgpack" && requested.name == "msgpack-core") {
                    useVersion(msgpackVersion)
                    because("msgpack-core advisory GHSA-cw39-r4h6-8j3x (CVE-2026-21452)")
                }
                if (requested.group == "com.google.protobuf" &&
                    requested.name == "protobuf-java" &&
                    requested.version?.startsWith("3.") == true
                ) {
                    useVersion(protobuf3Version)
                    because(
                        "protobuf-java 3.x advisories GHSA-4gg5-vx3j-xwc7, GHSA-735f-pc8j-v9w8, " +
                            "GHSA-g5ww-5jh7-63cx, GHSA-h4h5-3hr4-j3g2, GHSA-wrvw-hg22-4m67",
                    )
                }
                if (requested.group == "com.google.code.gson" && requested.name == "gson") {
                    useVersion(gsonVersion)
                    because("gson 2.8.6 advisory GHSA-4jrv-ppp4-jm57 (CVE-2022-25647)")
                }
            }
        }
    }

    // Automatically set artifact name based on project path to avoid conflicts
    // Converts project path (e.g., ":did:did-core") to artifact name (e.g., "did-did-core")
    // This prevents conflicts when multiple modules have the same final segment
    // NOTE: Previously excluded credentials:core from this configuration due to circular dependency issue
    // The circular dependency was caused by Kotlin plugin's archivesTaskOutputAsFriendModule feature
    // This has been fixed by renaming modules to avoid multiple ":core" suffixes
    afterEvaluate {
        // Only set archivesName if the BasePluginExtension is available
        // (provided by Java plugin, which is applied by Kotlin JVM plugin)
        // Skip projects that use java-platform plugin (like distribution:bom)
        if (!plugins.hasPlugin("java-platform")) {
            val artifactName =
                project.path
                    .removePrefix(":") // Remove leading colon
                    .replace(":", "-") // Replace colons with hyphens

            // Set archivesName on BasePluginExtension (affects all archive tasks)
            extensions.findByType<org.gradle.api.plugins.BasePluginExtension>()?.let {
                it.archivesName.set(artifactName)
            }
        }
    }

    afterEvaluate {
        // Standardize test dependencies across all modules.
        // This ensures consistency and makes it easier to update test dependency versions.
        // Modules can still add additional test dependencies if needed.
        // Only apply if the testImplementation configuration actually exists. The plain Java/Kotlin-JVM
        // plugins create it; the Kotlin Multiplatform plugin does NOT create a top-level
        // `testImplementation` (it uses `jvmTestImplementation` etc.), so KMP modules are skipped here
        // and configure their test deps directly in their own sourceSets blocks.
        if (configurations.findByName("testImplementation") != null) {
            project.dependencies {
                add("testImplementation", libs.bundles.test)
                add("testRuntimeOnly", libs.junit.jupiter.engine)
                add("testRuntimeOnly", libs.junit.platform.launcher)
            }
        }
        // Configure Kotlin compiler options for all subprojects.
        // Without explicit configuration, Gradle defaults to whatever JVM version Gradle itself is running on,
        // which can vary across environments and cause inconsistent builds.
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
            compilerOptions {
                // Explicitly set JVM target to 21 to ensure all modules compile to the same bytecode version.
                // This prevents issues where different developers/build environments use different JVM targets.
                jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
                // Enable strict null-safety for Java interop. Without this, Kotlin's null-safety doesn't
                // properly respect @Nullable/@NonNull annotations from Java libraries.
                freeCompilerArgs.add("-Xjsr305=strict")
            }
        }

        // Configure Java toolchain to ensure all subprojects use Java 21.
        // Without this, Gradle may use whatever Java version is available on the system,
        // leading to inconsistent build results across different environments.
        extensions.findByType<org.gradle.api.plugins.JavaPluginExtension>()?.apply {
            toolchain {
                languageVersion.set(
                    org.gradle.jvm.toolchain.JavaLanguageVersion
                        .of(21),
                )
            }
        }

        // Configure all test tasks to use JUnit Platform (JUnit 5).
        // Without this, Gradle defaults to JUnit 4, which doesn't match our JUnit Jupiter dependencies.
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            // Pinned rather than inherited. Thirty-seven assertions across eight test files are
            // written as Kotlin's `assert(...)`, which the compiler guards behind the JVM's -ea
            // flag: with assertions disabled every one of them becomes a no-op and the tests pass
            // unconditionally, reporting green while checking nothing. Gradle enables them by
            // default, so this changes no behaviour today — it stops that default being the only
            // thing standing between those tests and silently passing.
            enableAssertions = true
        }

        fun org.gradle.api.publish.PublishingExtension.configureTrustWeaveRepositories() {
            // Without a declared repository Gradle never creates a PublishToMavenRepository
            // task, so `publishToMavenLocal` is the only thing that works and the signing
            // requirement below is unreachable. The repository is always declared; the
            // credentials are read from the environment so an unconfigured machine fails with
            // a clear message instead of silently having no publish task at all.
            //
            // TRUSTWEAVE_PUBLISH_URL points at a staging repository for dry runs. Snapshots go
            // to TRUSTWEAVE_SNAPSHOT_URL. Both default to Sonatype Central.
            repositories {
                // The release workflow publishes ONLY here (no Central credentials), checksums and attests this
                // directory, then uploads it to Central with scripts/upload-to-central.py as its last step, so
                // the attested bytes are the uploaded bytes. `central` below serves snapshots and manual runs.
                maven {
                    name = "releaseStaging"
                    url = uri(rootProject.layout.buildDirectory.dir("release-staging"))
                }
                maven {
                    name = "central"
                    val release =
                        providers.environmentVariable("TRUSTWEAVE_PUBLISH_URL").getOrElse(
                            "https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/",
                        )
                    val snapshot =
                        providers.environmentVariable("TRUSTWEAVE_SNAPSHOT_URL").getOrElse(
                            "https://central.sonatype.com/repository/maven-snapshots/",
                        )
                    url = uri(if (project.version.toString().endsWith("SNAPSHOT")) snapshot else release)
                    credentials {
                        username = providers.environmentVariable("TRUSTWEAVE_PUBLISH_USERNAME").orNull
                        password = providers.environmentVariable("TRUSTWEAVE_PUBLISH_PASSWORD").orNull
                    }
                }
            }
        }

        fun org.gradle.api.publish.maven.MavenPom.configureTrustWeavePom() {
            name.set(project.name)
            description.set(
                project.description
                    ?: "TrustWeave ${project.name} module. " +
                    "See docs/api-reference/module-maturity.md for GA vs experimental guidance.",
            )
            url.set("https://github.com/geoknoesis/trustweave")

            licenses {
                license {
                    name.set("AGPL-3.0")
                    url.set("https://www.gnu.org/licenses/agpl-3.0.txt")
                }
            }

            developers {
                developer {
                    id.set("trustweave-team")
                    name.set("TrustWeave Team")
                    email.set("info@geoknoesis.com")
                }
            }

            // Maven Central validation rejects a POM without scm. Publication
            // fails at the staging step rather than at build time, so this is
            // easy to lose track of; the publishing smoke test asserts it.
            scm {
                connection.set("scm:git:https://github.com/geoknoesis/trustweave.git")
                developerConnection.set("scm:git:ssh://git@github.com/geoknoesis/trustweave.git")
                url.set("https://github.com/geoknoesis/trustweave")
            }

            issueManagement {
                system.set("GitHub Issues")
                url.set("https://github.com/geoknoesis/trustweave/issues")
            }
        }

        // Apply maven-publish plugin and configure publishing for all publishable subprojects that produce JAR files.
        // Skip java-platform projects (like BOM, which configure their own publishing) and unpublishedModules.
        val isJvmPublishable =
            (plugins.hasPlugin("org.jetbrains.kotlin.jvm") || plugins.hasPlugin("java")) &&
                !plugins.hasPlugin("java-platform") &&
                !plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")
        val isKmpPublishable = plugins.hasPlugin("org.jetbrains.kotlin.multiplatform")

        if (isJvmPublishable && project.path !in unpublishedModules) {
            // Apply maven-publish plugin if not already applied
            if (!plugins.hasPlugin("maven-publish")) {
                apply(plugin = "maven-publish")
            }

            // Publish -sources and -javadoc jars alongside the binary jar (Maven Central
            // requires both; IDEs use the sources jar for navigation). Both jars are added as
            // variants of the "java" component, so the existing from(components["java"])
            // publication picks them up automatically. Kotlin-only modules have no Java sources,
            // so the javadoc task is NO-SOURCE; when Dokka is enabled (see dokkaJavadoc above) its
            // javadoc-format output fills the jar instead of leaving it empty.
            extensions.findByType<org.gradle.api.plugins.JavaPluginExtension>()?.apply {
                withSourcesJar()
                withJavadocJar()
            }
            if (plugins.hasPlugin("org.jetbrains.dokka-javadoc")) {
                tasks.named<Jar>("javadocJar") {
                    from(tasks.named("dokkaGeneratePublicationJavadoc"))
                    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                }
            }

            // Configure Maven publishing
            configure<org.gradle.api.publish.PublishingExtension> {
                configureTrustWeaveRepositories()
                publications {
                    create<org.gradle.api.publish.maven.MavenPublication>("maven") {
                        from(components["java"])

                        // Set artifact ID based on project path (matches archivesName configuration)
                        val artifactName =
                            project.path
                                .removePrefix(":")
                                .replace(":", "-")
                        artifactId = artifactName
                        if (tasks.findByName("cyclonedxDirectBom") != null) {
                            tasks.named<org.cyclonedx.gradle.CyclonedxDirectTask>("cyclonedxDirectBom") {
                                componentName = artifactName
                            }
                        }

                        pom {
                            configureTrustWeavePom()
                        }
                    }
                }
            }
        } else if (isKmpPublishable && project.path !in unpublishedModules) {
            if (!plugins.hasPlugin("maven-publish")) {
                apply(plugin = "maven-publish")
            }

            val artifactName =
                project.path
                    .removePrefix(":")
                    .replace(":", "-")
            if (tasks.findByName("cyclonedxDirectBom") != null) {
                tasks.named<org.cyclonedx.gradle.CyclonedxDirectTask>("cyclonedxDirectBom") {
                    componentName = artifactName
                }
            }

            configure<org.gradle.api.publish.PublishingExtension> {
                configureTrustWeaveRepositories()
                publications.withType<org.gradle.api.publish.maven.MavenPublication>().configureEach {
                    val pubName = name
                    val resolvedArtifactId =
                        if (pubName == "kotlinMultiplatform") artifactName else "$artifactName-$pubName"
                    artifactId = resolvedArtifactId

                    // Maven Central requires a -javadoc jar on every publication carrying a jar.
                    // Each KMP publication gets its own javadoc Jar task so signing tasks have
                    // disjoint outputs.
                    val javadocTaskName = "${pubName}JavadocJar"
                    val pubJavadocJar =
                        if (tasks.findByName(javadocTaskName) != null) {
                            tasks.named<Jar>(javadocTaskName)
                        } else {
                            tasks.register<Jar>(javadocTaskName) {
                                archiveBaseName.set(resolvedArtifactId)
                                archiveClassifier.set("javadoc")
                            }
                        }
                    artifact(pubJavadocJar)

                    pom {
                        configureTrustWeavePom()
                    }
                }
            }
        }
    }
}

// Root project (e.g. ktlint): on Windows keep outputs out of the repo so IDE tooling does not lock build/.
// Subprojects already use %LOCALAPPDATA%/TrustWeave/gradle-build/... unless trustweave.windowsInRepoBuild=true.
val trustweaveRootWindowsExternal =
    System.getProperty("os.name", "").lowercase(java.util.Locale.ROOT).contains("windows") &&
        (findProperty("trustweave.windowsInRepoBuild") as? String)?.equals("true", ignoreCase = true) != true
if (trustweaveRootWindowsExternal) {
    val localAppData =
        System.getenv("LOCALAPPDATA")
            ?: System.getenv("USERPROFILE")
            ?: System.getProperty("java.io.tmpdir")
    val rootOut =
        File(
            File(localAppData, "TrustWeave/gradle-build"),
            "${rootProject.name}/_root",
        ).absoluteFile
    layout.buildDirectory.set(objects.directoryProperty().fileValue(rootOut))
}

// Root `clean`: same eviction as subprojects (outputs under _root can still be locked by tooling).
afterEvaluate {
    tasks.findByName("clean")?.doFirst("trustweaveEvictRootBuildDirForClean") {
        LockedOutputEviction.evict(layout.buildDirectory.get().asFile)
    }
}

/**
 * Empties a build directory before Gradle's own `clean` runs. On Windows an IDE, language server
 * or antivirus often holds a JAR open, and Gradle's Delete then fails with "Unable to delete file".
 * Each file is deleted, or moved aside into a temp stash when the delete is refused; empty
 * directories are removed. Locked leftovers are retried for up to 20 rounds, 250 ms apart.
 * Shared by the root project and every subproject so the two copies cannot drift.
 */
object LockedOutputEviction {
    private const val MAX_ROUNDS = 20
    private const val PAUSE_MS = 250L

    fun evict(buildDir: File) {
        if (!buildDir.exists()) {
            return
        }
        val stashRoot =
            File(System.getProperty("java.io.tmpdir"), "trustweave-gradle-clean-stash").apply { mkdirs() }
        for (round in 0 until MAX_ROUNDS) {
            if (!buildDir.exists() || !evictOnce(buildDir, stashRoot)) {
                return
            }
            if (round < MAX_ROUNDS - 1) {
                Thread.sleep(PAUSE_MS)
            }
        }
    }

    /** One pass over the build directory; returns true when something is still stuck. */
    private fun evictOnce(
        buildDir: File,
        stashRoot: File,
    ): Boolean {
        var anyStillStuck = false
        buildDir.walkBottomUp().forEach { f ->
            if (!f.exists()) {
                return@forEach
            }
            when {
                f.isFile -> {
                    if (f.delete()) {
                        return@forEach
                    }
                    val ext = f.extension
                    val base = if (ext.isEmpty()) f.name else f.name.removeSuffix(".$ext")
                    val dest = File(stashRoot, "$base-${System.nanoTime()}${if (ext.isEmpty()) "" else ".$ext"}")
                    try {
                        java.nio.file.Files.move(
                            f.toPath(),
                            dest.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: Exception) {
                        anyStillStuck = true
                    }
                }
                f.isDirectory && f != buildDir -> {
                    val kids = f.listFiles()
                    if ((kids == null || kids.isEmpty()) && !f.delete()) {
                        anyStillStuck = true
                    }
                }
            }
        }
        return anyStillStuck
    }
}

// Configure Gradle Wrapper to use a specific Gradle version.
// The wrapper allows developers to build the project without installing Gradle locally.
// When updating the wrapper, run: ./gradlew wrapper --gradle-version <version>
// Without --gradle-version the task regenerates the version already recorded in
// gradle/wrapper/gradle-wrapper.properties, so that file stays the single source of truth.
tasks.wrapper {
    val recorded =
        Regex("""gradle-([^/]+?)-(?:bin|all)\.zip""")
            .find(file("gradle/wrapper/gradle-wrapper.properties").readText())
            ?.groupValues
            ?.get(1)
    gradleVersion = recorded ?: error("gradle-wrapper.properties has no distributionUrl version")
}
