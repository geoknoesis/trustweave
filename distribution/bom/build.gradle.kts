plugins {
    `java-platform`
    `maven-publish`
}

description = "TrustWeave Bill of Materials"

javaPlatform {
    allowDependencies()
}

// Constraints cover every published TrustWeave module so consumers can align versions
// with a single platform import. Intentionally excluded:
//   - :testkit               (test-support module; must not be steered onto prod classpaths)
//   - :distribution:examples / :distribution:conformance (sample/verification projects; unpublished)
//   - Pure stub modules (unpublishedModules in root build.gradle.kts)
dependencies {
    // Align Kotlinx runtime ABIs (e.g., kotlinx-coroutines 1.11+ runBlockingK) for downstream consumers
    api(platform("org.jetbrains.kotlinx:kotlinx-coroutines-bom:${libs.versions.kotlinx.coroutines.asProvider().get()}"))
    api(platform("org.jetbrains.kotlinx:kotlinx-serialization-bom:${libs.versions.kotlinx.serialization.get()}"))

    constraints {
        // Core
        api(project(":common"))
        api(project(":common-mp"))
        api(project(":observability"))
        api(project(":trust"))
        api(project(":contract"))
        api(project(":distribution:all"))

        // DID domain
        api(project(":did:did-core"))
        api(project(":did:did-identifiers-mp"))
        api(project(":did:registrar"))
        api(project(":did:registrar-server-ktor"))
        api(project(":did:registrar-server-spring"))
        api(project(":did:plugins:base"))
        api(project(":did:plugins:sidetree-core"))
        api(project(":did:plugins:key"))
        api(project(":did:plugins:web"))
        api(project(":did:plugins:ethr"))
        api(project(":did:plugins:ion"))
        api(project(":did:plugins:polygon"))
        api(project(":did:plugins:sol"))
        api(project(":did:plugins:peer"))
        api(project(":did:plugins:plc"))
        api(project(":did:plugins:cheqd"))
        api(project(":did:plugins:jwk"))
        api(project(":did:plugins:godiddy"))
        api(project(":did:plugins:orb"))
        api(project(":did:plugins:ebsi"))
        api(project(":did:plugins:webvh"))
        api(project(":did:plugins:cel"))

        // Wallet domain
        api(project(":wallet:wallet-core"))
        api(project(":wallet:wallet-core-mp"))
        api(project(":wallet:wallet-services"))
        api(project(":wallet:plugins:database"))
        api(project(":wallet:plugins:file"))
        api(project(":wallet:plugins:cloud"))

        // KMS domain
        api(project(":kms:kms-core"))
        api(project(":kms:plugins:inmemory"))
        api(project(":kms:plugins:aws"))
        api(project(":kms:plugins:azure"))
        api(project(":kms:plugins:google"))
        api(project(":kms:plugins:hashicorp"))
        api(project(":kms:plugins:ibm"))
        api(project(":kms:plugins:thales"))
        api(project(":kms:plugins:cyberark"))
        api(project(":kms:plugins:fortanix"))
        api(project(":kms:plugins:cloudhsm"))
        api(project(":kms:plugins:waltid"))
        api(project(":kms:plugins:pkcs11"))

        // Anchors domain
        api(project(":anchors:anchor-core"))
        api(project(":anchors:plugins:evm-base"))
        api(project(":anchors:plugins:algorand"))
        api(project(":anchors:plugins:polygon"))
        api(project(":anchors:plugins:ethereum"))
        api(project(":anchors:plugins:base"))
        api(project(":anchors:plugins:arbitrum"))
        api(project(":anchors:plugins:optimism"))
        api(project(":anchors:plugins:zksync"))
        api(project(":anchors:plugins:bitcoin"))
        api(project(":anchors:plugins:cardano"))
        api(project(":anchors:plugins:ganache"))
        api(project(":anchors:plugins:indy"))

        // Credentials domain
        api(project(":credentials:credential-api"))
        api(project(":credentials:credential-models-mp"))
        api(project(":credentials:plugins:status-list:database"))
        api(project(":credentials:plugins:status-list:bitstring"))
        api(project(":credentials:plugins:status-list:token"))
        api(project(":credentials:plugins:status-list:publishing"))
        api(project(":credentials:plugins:status-list:server"))
        api(project(":credentials:plugins:anchor"))
        api(project(":credentials:plugins:digital-credentials-api"))
        api(project(":credentials:plugins:render-method"))
        api(project(":credentials:plugins:barcodes"))
        api(project(":credentials:plugins:platforms:entra"))
        api(project(":credentials:plugins:oidc4vci"))
        api(project(":credentials:plugins:oidc4vp"))
        api(project(":credentials:plugins:didcomm"))
        api(project(":credentials:plugins:chapi"))
        api(project(":credentials:plugins:presentation-exchange"))
        api(project(":credentials:plugins:siop"))
        api(project(":credentials:plugins:openid-federation"))
        api(project(":credentials:plugins:mdl"))
        api(project(":credentials:plugins:verifiable-intent"))
        api(project(":credentials:plugins:eudiw"))
        api(project(":credentials:plugins:jades"))
        api(project(":credentials:plugins:avp-micro"))
        api(project(":credentials:avp-authorization-server"))
        api(project(":credentials:oidc4vci-server"))
        api(project(":credentials:vc-api-server"))

        // Signatures domain (eIDAS QES)
        api(project(":signatures:tsa-core"))
        api(project(":signatures:trust-lists"))
        api(project(":signatures:jades"))
        api(project(":signatures:cades"))
        api(project(":signatures:xades"))
        api(project(":signatures:etsi-validation"))

        // Trust Registry domain
        api(project(":trust-registry:trust-registry-core"))
        api(project(":trust-registry:plugins:database"))
        api(project(":trust-registry:trust-registry-server"))

        // Security-patched third-party transitive dependencies (mirrors root build.gradle.kts
        // CVE pins so BOM adopters automatically inherit the patched versions)

        // Jackson 3 (tools.jackson): GHSA-2m67-wjpj-xhg9, GHSA-5hh8-q8hv-fr38, GHSA-9fxm-vc8v-hj55, GHSA-rcqc-6cw3-h962
        api("tools.jackson.core:jackson-core:${libs.versions.jackson3.get()}")
        api("tools.jackson.core:jackson-databind:${libs.versions.jackson3.get()}")

        // Jackson 2: GHSA-3pjw-73gf-8qr5, GHSA-72hv-8253-57qq, GHSA-7hhh-6rmp-j9qf and others
        api("com.fasterxml.jackson.core:jackson-core:${libs.versions.jackson.get()}")
        api("com.fasterxml.jackson.core:jackson-databind:${libs.versions.jackson.get()}")
        api("com.fasterxml.jackson.core:jackson-annotations:${libs.versions.jacksonAnnotations.get()}")
        api("com.fasterxml.jackson.dataformat:jackson-dataformat-cbor:${libs.versions.jackson.get()}")
        api("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:${libs.versions.jackson.get()}")
        api("com.fasterxml.jackson.module:jackson-module-kotlin:${libs.versions.jackson.get()}")

        // Bouncy Castle: GHSA-574f-3g2m-x479, GHSA-9pwp-9qqc-pr26, GHSA-c3fc-8qff-9hwx
        api("org.bouncycastle:bcprov-jdk18on:${libs.versions.bouncycastle.get()}")
        api("org.bouncycastle:bcpkix-jdk18on:${libs.versions.bouncycastle.get()}")
        api("org.bouncycastle:bcutil-jdk18on:${libs.versions.bouncycastle.get()}")
        api("org.bouncycastle:bcprov-lts8on:${libs.versions.bclts.get()}")
        api("org.bouncycastle:bcpkix-lts8on:${libs.versions.bclts.get()}")
        api("org.bouncycastle:bcutil-lts8on:${libs.versions.bclts.get()}")

        // Netty: intentionally NOT pinned to a single major.minor line in this BOM.
        // AWS SDK v2 and Azure SDK KMS plugins require Netty 4.1 (binary-incompatible with 4.2),
        // while Ktor 3 uses Netty 4.2. Pinning Netty 4.2 here would force Netty 4.2 onto Netty 4.1
        // cloud SDK consumers and cause NoSuchMethodError/NoClassDefFoundError at runtime.
        // Consumers should align Netty per line using io.netty:netty-bom (4.1.139.Final or 4.2.18.Final).

        // Vert.x 4.5: GHSA-3g76-f9xq-8vp6 (CVE-2026-6860) and GHSA-cphf-4846-3xx9 (CVE-2026-1002)
        api("io.vertx:vertx-core:${libs.versions.vertx45.get()}")

        // msgpack-core: GHSA-cw39-r4h6-8j3x (CVE-2026-21452)
        api("org.msgpack:msgpack-core:${libs.versions.msgpack.get()}")

        // gson: GHSA-4jrv-ppp4-jm57 (CVE-2022-25647) (transitive via didcommx -> tink)
        api("com.google.code.gson:gson:${libs.versions.gson.get()}")
    }
}

publishing {
    // java-platform projects are skipped by the root script's publishing block, so the BOM
    // declares its own repository and full POM. Maven Central rejects a POM without scm.
    repositories {
        // The release workflow publishes only here, then checksums, attests and uploads the directory to Central
        // (see the root build script and .github/workflows/release-evidence.yml).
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
    publications {
        create<MavenPublication>("maven") {
            from(components["javaPlatform"])
            artifactId = "distribution-bom"

            pom {
                name.set("TrustWeave BOM")
                description.set("Bill of Materials for TrustWeave modules")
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
        }
    }
}
