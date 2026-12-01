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

pluginManagement {
	repositories {
		gradlePluginPortal()
		// Fallback for plugin classpath artifacts (e.g. kotlin-stdlib) when the portal mirror hiccups.
		mavenCentral()
	}
}

plugins {
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "OpenEco"

include("api")

if (file("stress-addon").exists()) {
	include("stress-addon")
}

if (file("enhancements-addon").exists()) {
	include("enhancements-addon")
}

if (file("proxy-addon").exists()) {
	include("proxy-addon")
}

if (file("migrator-addon").exists()) {
	include("migrator-addon")
}
