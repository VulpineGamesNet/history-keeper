import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
	`java-library`
	id("com.gtnewhorizons.retrofuturagradle") version "1.4.9"
	id("com.gradleup.shadow") version "8.3.9"
	id("me.modmuss50.mod-publish-plugin") version "2.1.1"
}

val modId = property("mod_id") as String
val modVersion = property("mod_version") as String
val mcVersion = property("mc_version") as String

group = "com.vulpine.historykeeper"
version = "$modVersion-forge+$mcVersion"
base.archivesName.set(modId)

java {
	toolchain {
		languageVersion.set(JavaLanguageVersion.of(8))
	}
	withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
	options.encoding = "UTF-8"
}

minecraft {
	mcVersion.set("1.12.2")
	username.set("Developer")
	// Tags.VERSION for the @Mod annotation, so the version lives in gradle.properties only
	injectedTags.put("VERSION", modVersion)
}

tasks.injectTags {
	outputClassName.set("com.vulpine.historykeeper.Tags")
}

// Everything in `shade` is bundled into the mod jar: 1.12.2 has no jar-in-jar and packs like
// RLCraft ship no JDBC driver. MariaDB is relocated so it cannot clash with a copy another mod
// bundles. sqlite-jdbc is NOT: its native library binds to the org.sqlite class names. Wallet's
// 1.12.2 build ships the same sqlite-jdbc version, so whichever copy loads first fits both.
val shade: Configuration by configurations.creating
configurations.implementation.get().extendsFrom(shade)

repositories {
	mavenCentral()
}

dependencies {
	// waffle-jna is Windows-only SSPI auth and drags in JNA, which Minecraft already ships.
	shade("org.mariadb.jdbc:mariadb-java-client:3.4.1") { exclude(group = "com.github.waffle") }
	// Both drivers fall back to java.util.logging when slf4j is absent.
	shade("org.xerial:sqlite-jdbc:3.46.1.3") { exclude(group = "org.slf4j") }
}

tasks.processResources {
	inputs.property("version", modVersion)
	inputs.property("mcversion", mcVersion)
	filesMatching("mcmod.info") {
		expand("version" to modVersion, "mcversion" to mcVersion)
	}
}

tasks.named<ShadowJar>("shadowJar") {
	configurations = listOf(shade)
	archiveClassifier.set("shadow-dev")
	relocate("org.mariadb.jdbc", "com.vulpine.historykeeper.shadow.mariadb")
	mergeServiceFiles()
	// FML 1.12 scans every class in a mod jar and logs an error for Java 9+ module descriptors;
	// multi-release variants are dead weight on Java 8.
	exclude("module-info.class", "**/module-info.class", "META-INF/versions/**", "META-INF/maven/**")
	exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

// The release jar is the reobfuscated SHADED jar, not the plain one.
tasks.named<com.gtnewhorizons.retrofuturagradle.mcp.ReobfuscatedJar>("reobfJar") {
	inputJar.set(tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile })
}

tasks.jar {
	archiveClassifier.set("dev")
}

// Publishing to CurseForge, with the same PUB_* variables and rules as the build at the repository
// root: a dry run unless PUB_MODS_ENABLE=true and PUB_DRY_RUN is not true.
fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }
fun envTrue(name: String) = env(name).equals("true", ignoreCase = true)

/** The newest release's notes: the first "## " section, without its heading. */
fun latestChangelogSection(changelog: String): String =
	changelog.lines().dropWhile { !it.startsWith("## ") }.drop(1).takeWhile { !it.startsWith("## ") }.joinToString("\n").trim()

publishMods {
	dryRun.set(envTrue("PUB_DRY_RUN") || !envTrue("PUB_MODS_ENABLE"))

	file.set(tasks.named<com.gtnewhorizons.retrofuturagradle.mcp.ReobfuscatedJar>("reobfJar").flatMap { it.archiveFile })
	additionalFiles.from(tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile })
	type.set(STABLE)
	version.set(project.version.toString())
	displayName.set("${property("mod_name")} $modVersion Forge $mcVersion")
	changelog.set(providers.fileContents(layout.projectDirectory.file("CHANGELOG.md")).asText.map(::latestChangelogSection))
	modLoaders.add("forge")

	env("PUB_CURSEFORGE_PROJECT_ID")?.let { id ->
		curseforge {
			projectId.set(id)
			accessToken.set(env("PUB_CURSEFORGE_TOKEN"))
			minecraftVersions.add(mcVersion)
			javaVersions.add(JavaVersion.VERSION_1_8)
			// Server side only, as for the NeoForge build.
			client.set(false)
			server.set(true)
		}
	}
}
