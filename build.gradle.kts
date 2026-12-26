plugins {
    `java-library`
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.plugin"
version = "1.0.5"
description = "AFK Dummy - Spawn fake players for chunk loading and farm mechanics"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

repositories {
    mavenCentral()
}

dependencies {
    paperweight.paperDevBundle("26.4.1.build.+")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.bstats:bstats-bukkit:3.2.1")

    // Test dependencies
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
    testImplementation("org.mockito:mockito-core:5.25.0")
    testImplementation("org.mockito:mockito-junit-jupiter:5.25.0")
}

tasks.processResources {
    val props = mapOf("version" to project.version, "description" to (project.description ?: ""))
    inputs.properties(props)
    filesMatching("plugin.yml") {
        expand(props)
    }
}

tasks.shadowJar {
    archiveClassifier.set("")
    relocate("org.bstats", "com.plugin.afkdummy.bstats")
    minimize()
}

tasks.test {
    useJUnitPlatform()
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
