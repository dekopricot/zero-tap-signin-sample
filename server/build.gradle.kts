plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    application
}

group = "stub"
version = "0.1.0"

val ktorVersion = "3.3.3"


dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("ch.qos.logback:logback-classic:1.5.18")
    implementation("com.nimbusds:nimbus-jose-jwt:10.11")
    implementation("com.webauthn4j:webauthn4j-core:0.32.0.RELEASE")

    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation(kotlin("test"))
    testImplementation("com.webauthn4j:webauthn4j-test:0.32.0.RELEASE")
}

kotlin { jvmToolchain(21) }

application { mainClass.set("stub.ApplicationKt") }

tasks.test { useJUnitPlatform() }
