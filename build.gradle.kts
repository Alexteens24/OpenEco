/*
 * Copyright 2026 alexisbinh
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import org.gradle.api.artifacts.ExternalModuleDependency
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    java
    `java-library`
    id("com.gradleup.shadow") version "9.6.1"
}

group = "dev.alexisbinh"
version = "1.8.0-snapshot"

allprojects {
    repositories {
        maven("https://repo.faststats.dev/releases")
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    exclusiveContent {
        forRepository {
            maven("https://repo.papermc.io/repository/maven-public/")
        }
        filter {
            includeGroupByRegex("""io\.papermc\..*""")
        }
    }
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.io/repository/creatorfromhell/")
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/")
}

dependencies {
    api(project(":api"))
    compileOnly("io.papermc.paper:paper-api:26.3.build.278-stable")
    compileOnly("net.milkbowl.vault:VaultUnlockedAPI:2.21")
    compileOnly("me.clip:placeholderapi:2.12.3")
    compileOnly("org.xerial:sqlite-jdbc:3.55.0.0")
    compileOnly("com.h2database:h2:2.5.252")
    implementation("org.bstats:bstats-bukkit:3.2.1")
    implementation("dev.faststats.metrics:bukkit:0.30.1")
    compileOnly("com.zaxxer:HikariCP:7.1.0")
    // API used by OpenEcoLoader to resolve the runtime libraries (bundled by the server).
    compileOnly("org.apache.maven.resolver:maven-resolver-api:2.0.27")
    compileOnly("com.mysql:mysql-connector-j:26.10.0") {
        exclude(group = "com.google.protobuf") // only needed for X Protocol (mysqlx://), not standard JDBC
    }
    compileOnly("org.mariadb.jdbc:mariadb-java-client:4.0.0")
    compileOnly("org.postgresql:postgresql:42.7.15")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testImplementation("org.mockito:mockito-junit-jupiter:5.25.0")
    testImplementation("io.papermc.paper:paper-api:26.3.build.278-stable")
    testImplementation("net.milkbowl.vault:VaultUnlockedAPI:2.21")
    testImplementation("me.clip:placeholderapi:2.12.3")
    testImplementation("com.zaxxer:HikariCP:7.1.0")
    testRuntimeOnly("com.mysql:mysql-connector-j:26.10.0")
    testRuntimeOnly("org.mariadb.jdbc:mariadb-java-client:4.0.0")
    testRuntimeOnly("org.postgresql:postgresql:42.7.15")
    testRuntimeOnly("com.h2database:h2:2.5.252")
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Paper resolves these coordinates at runtime via OpenEcoLoader, while the build uses compileOnly.
// Derive openeco-libraries.txt from the declared compileOnly versions so a dependency bump
// (Dependabot only edits this file) can never desync the runtime libraries.
val runtimeLibraryCoordinates = listOf(
    "com.zaxxer:HikariCP",
    "org.xerial:sqlite-jdbc",
    "com.h2database:h2",
    "com.mysql:mysql-connector-j",
    "org.mariadb.jdbc:mariadb-java-client",
    "org.postgresql:postgresql",
)

val runtimeLibraryVersions = configurations.named("compileOnly").get().dependencies
    .withType<ExternalModuleDependency>()
    .associate { "${it.group}:${it.name}" to it.version }

val runtimeLibrariesList = runtimeLibraryCoordinates.joinToString("\n") { coordinate ->
    val version = runtimeLibraryVersions[coordinate]
    check(!version.isNullOrBlank()) {
        "runtime library $coordinate has no versioned compileOnly dependency in build.gradle.kts"
    }
    "$coordinate:$version"
}

tasks.test {
    useJUnitPlatform {
        excludeTags("stress")
    }
}

val stressTest = tasks.register<Test>("stressTest") {
    description = "Runs concurrency stress suites against real H2/SQLite storage"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("stress")
    }
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed", "skipped")
    }
}

tasks.compileJava {
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.jar {
    archiveClassifier.set("plain")
}

tasks.named<ShadowJar>("shadowJar") {
    archiveClassifier.set("")
    relocate("org.bstats", "dev.alexisbinh.openeco.libs.bstats")
    relocate("dev.faststats", "dev.alexisbinh.openeco.libs.faststats")
    from("LICENSE") {
        into("")
    }
    from("NOTICE") {
        into("")
    }
}

tasks.assemble {
    dependsOn(tasks.named("shadowJar"))
}

if (providers.environmentVariable("JITPACK").orNull == "true") {
    tasks.named<Jar>("jar") { enabled = false }
    tasks.named<ShadowJar>("shadowJar") { enabled = false }
    tasks.named("assemble") { enabled = false }
}

tasks.processResources {
    val props = mapOf("version" to version, "libraries" to runtimeLibrariesList)
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching(listOf("paper-plugin.yml", "openeco-libraries.txt")) {
        expand(props)
    }
}
