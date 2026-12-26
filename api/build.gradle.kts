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

plugins {
    `java-library`
    `maven-publish`
}

group = findProperty("group")?.toString() ?: "dev.alexisbinh"
version = findProperty("version")?.toString() ?: rootProject.version.toString()

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
    withJavadocJar()
    withSourcesJar()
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
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.278-stable")
    compileOnly("org.jetbrains:annotations:26.1.0")
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            groupId = project.group.toString()
            artifactId = if (project.group.toString().startsWith("com.github.")) {
                "OpenEco"
            } else {
                "openeco-api"
            }
            version = project.version.toString()
        }
    }
}
