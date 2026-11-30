plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

group = "org.trustweave.credentials"

// org.didcommx:didcomm is a fat JAR that embeds com.nimbusds.* (built against ~9.16-preview).
// A separate nimbus-jose-jwt on the classpath causes split packages / NoSuchMethodError at runtime.
// The embedded Nimbus 9.16-preview.1 and json-smart 2.4.7 carry known DoS advisories that neither
// Dependabot nor the catalog can fix; see SECURITY.md "Known Dependency Risks". The OSV-Scanner job in
// .github/workflows/security.yml scans this JAR's contents so the embedded copies stay visible.
configurations.configureEach {
    exclude(group = "com.nimbusds", module = "nimbus-jose-jwt")
}

dependencies {
    // Credential API (includes exchange API)
    implementation(project(":credentials:credential-api"))

    implementation(project(":did:did-core"))
    implementation(project(":kms:kms-core"))
    implementation(project(":common"))

    // Kotlinx dependencies
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)

    // Logging
    implementation(libs.slf4j.api)

    // Cryptography
    implementation(libs.bouncycastle.prov)
    implementation(libs.bouncycastle.pkix)

    // DIDComm library (production crypto implementation)
    implementation(libs.didcommx)

    // Patch vulnerable transitive dependencies pulled in by didcommx -> tink (protobuf-java 3.14.0, gson 2.8.6)
    // so published POMs and runtime classpaths inherit fixed versions (GHSA-4gg5-vx3j-xwc7, GHSA-4jrv-ppp4-jm57,
    // GHSA-735f-pc8j-v9w8, GHSA-g5ww-5jh7-63cx, GHSA-h4h5-3hr4-j3g2, GHSA-wrvw-hg22-4m67).
    constraints {
        implementation("com.google.protobuf:protobuf-java:${libs.versions.protobuf3.get()}")
        implementation("com.google.code.gson:gson:${libs.versions.gson.get()}")
    }

    // HTTP client for message delivery
    implementation(libs.okhttp)

    // Database support (optional, for persistent storage)
    // Uncomment when using database storage:
    // implementation("com.zaxxer:HikariCP:5.0.1")
    // implementation("org.postgresql:postgresql:42.6.0")

    // MongoDB support (optional, for NoSQL storage)
    // Uncomment when using MongoDB storage:
    // implementation("org.mongodb:mongodb-driver-kotlin-coroutine:4.11.0")
    // For compilation only (Document class reference):
    compileOnly(libs.mongodb.bson)

    // Test dependencies
    testImplementation(project(":testkit"))
    testImplementation(project(":kms:kms-core"))
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.h2)
    testImplementation(libs.mongodb.bson)
}
