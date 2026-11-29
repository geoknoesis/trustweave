// Configure plugin management - this defines repositories and plugin versions
// that can be used across all build scripts without specifying versions again.
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }

    // Declare plugin versions here so subprojects can use them without specifying versions.
    // For example, subprojects can use kotlin("jvm") and Gradle will automatically use version 2.3.21.
    plugins {
        kotlin("jvm") version "2.4.21"
        kotlin("multiplatform") version "2.4.21"
        kotlin("plugin.serialization") version "2.4.21"
        id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
    }
}

// Set the root project name (used for artifact names and project identification).
rootProject.name = "trustweave"

// Core modules
include("common")
include("observability")
include("common-mp")
include("trust")
include("testkit")
include("contract")

// DID domain
include("did:did-core")
include("did:did-identifiers-mp")
include("did:registrar")
include("did:registrar-server-ktor")
include("did:registrar-server-spring")
include("did:plugins:base")
include("did:plugins:sidetree-core")
include("did:plugins:key")
include("did:plugins:web")
include("did:plugins:ethr")
include("did:plugins:ion")
include("did:plugins:polygon")
include("did:plugins:sol")
include("did:plugins:peer")
include("did:plugins:ens")
include("did:plugins:plc")
include("did:plugins:cheqd")
include("did:plugins:jwk")
include("did:plugins:godiddy")
include("did:plugins:threebox")
include("did:plugins:btcr")
include("did:plugins:tezos")
include("did:plugins:orb")
include("did:plugins:ebsi")
include("did:plugins:webvh")
include("did:plugins:cel")

// Wallet domain
include("wallet:wallet-core")
include("wallet:wallet-services")
include("wallet:plugins:database")
include("wallet:plugins:file")
include("wallet:plugins:cloud")

// KMS domain
include("kms:kms-core")
include("kms:plugins:aws")
include("kms:plugins:azure")
include("kms:plugins:google")
include("kms:plugins:hashicorp")
include("kms:plugins:ibm")
include("kms:plugins:thales")
include("kms:plugins:cyberark")
include("kms:plugins:fortanix")
include("kms:plugins:thales-luna")
include("kms:plugins:utimaco")
include("kms:plugins:cloudhsm")
include("kms:plugins:entrust")
include("kms:plugins:inmemory")
include("kms:plugins:waltid")
include("kms:plugins:pkcs11")
include("kms:plugins:venafi")

// Anchors domain
include("anchors:anchor-core")
include("anchors:plugins:evm-base")
include("anchors:plugins:algorand")
include("anchors:plugins:polygon")
include("anchors:plugins:ethereum")
include("anchors:plugins:base")
include("anchors:plugins:arbitrum")
include("anchors:plugins:optimism")
include("anchors:plugins:zksync")
include("anchors:plugins:bitcoin")
include("anchors:plugins:starknet")
include("anchors:plugins:cardano")
include("anchors:plugins:ganache")
include("anchors:plugins:indy")

// Credentials domain
include("credentials:credential-api")
// credentials:credential-core removed - all functionality migrated to credential-api and plugins
include("credentials:plugins:status-list:database")
include("credentials:plugins:anchor")
include("credentials:plugins:platforms:servicenow")
include("credentials:plugins:platforms:salesforce")
include("credentials:plugins:platforms:entra")
include("credentials:plugins:oidc4vci")
include("credentials:plugins:oidc4vp")
include("credentials:plugins:didcomm")
include("credentials:plugins:chapi")
include("credentials:plugins:status-list:bitstring")
include("credentials:plugins:status-list:token")
include("credentials:plugins:status-list:publishing")
include("credentials:plugins:status-list:server")
include("credentials:plugins:presentation-exchange")
include("credentials:plugins:siop")
include("credentials:plugins:openid-federation")
include("credentials:plugins:mdl")
include("credentials:plugins:verifiable-intent")
include("credentials:plugins:eudiw")
include("credentials:plugins:jades")
include("credentials:plugins:avp-micro")
include("credentials:avp-authorization-server")
include("credentials:oidc4vci-server")
include("credentials:vc-api-server")
include("credentials:plugins:digital-credentials-api")
include("credentials:plugins:bbs")
include("credentials:plugins:render-method")
include("credentials:plugins:barcodes")

// Signatures domain (eIDAS QES support — see docs/architecture/eidas-qes-design.md)
include("signatures:tsa-core")
include("signatures:trust-lists")
include("signatures:jades")
include("signatures:cades")
include("signatures:xades")
include("signatures:pades")
include("signatures:etsi-validation")

// Trust Registry domain
include("trust-registry:trust-registry-core")
include("trust-registry:plugins:database")
include("trust-registry:trust-registry-server")

// Distribution
include("distribution:all")
include("distribution:bom")
include("distribution:examples")
include("distribution:conformance")

// Kotlin Multiplatform scaffolds (Strategy A migration; v1: empty scaffolds only)
include("wallet:wallet-core-mp")
include("credentials:credential-models-mp")
