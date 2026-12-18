package junitbuild.xdl

import buildparameters.BuildParametersExtension
import com.diffplug.gradle.spotless.SpotlessExtension
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import junitbuild.extensions.artifactGroup
import junitbuild.extensions.mavenizedProjects
import junitbuild.extensions.modularProjects
import junitbuild.extensions.withArchiveOperations
import junitbuild.java.WriteArtifactsFile
import junitbuild.shadow.ConfigurationMetadataMergingTransformer
import org.gradle.api.Project
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.RelativePath
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.tasks.Sync
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType

// The build logic of single projects other than tests: the root project, the BOM and the
// standalone console launcher.

/**
 * The root project: the base conventions, the `http://` check, the coverage report of all modules,
 * and Spotless for the scripts and the YAML files of the whole repository.
 */
internal fun Project.configureBuildRoot() {
	pluginManager.apply("com.diffplug.spotless")

	applyBaseConventions()
	applyCheckstyleNohttp()
	applyJacocoAggregationConventions()

	val deps = dependencies
	modularProjects.forEach {
		deps.add("jacocoAggregation", it)
	}

	// The checks of the included build `gradle/plugins` would otherwise never run in CI.
	val integTest = gradle.includedBuild("plugins").task(":declarative:integTest")
	tasks.named("check") {
		dependsOn(integTest)
	}

	configure<SpotlessExtension> {
		format("misc") {
			target("*.gradle.kts", "*/*.gradle.kts", "gradle/plugins/**/*.gradle.kts")
			targetExclude("gradle/plugins/**/build/**")
			leadingSpacesToTabs()
			trimTrailingWhitespace()
			endWithNewline()
		}
		yaml {
			target(
				"*.yml", "*.yaml",
				".github/**/*.yml", ".github/**/*.yaml",
				"gradle/**/*.yml", "gradle/**/*.yaml"
			)
		}
	}
}

/**
 * The BOM: a constraint on every published project, at the JitPack version when JitPack builds it.
 * The generated POM fails the build unless it has one `<dependencies>` element and no scopes.
 */
internal fun Project.configureBom() {
	pluginManager.apply("java-platform")
	pluginManager.apply("maven-publish")
	pluginManager.apply("junitbuild.build-parameters")
	val buildParameters = the<BuildParametersExtension>()

	val jitPackVersion = buildParameters.jitpack.version
		.map { value -> "(.+)-[0-9a-f]+-\\d+".toRegex().matchEntire(value)!!.groupValues[1] + "-SNAPSHOT" }
	val constraints = dependencies.constraints
	mavenizedProjects.sortedBy { it.name }
		.forEach {
			constraints.add("api",
				jitPackVersion
					.map<Any> { version -> "${buildParameters.publishing.group.getOrElse(it.artifactGroup)}:${it.name}:${version}" }
					.orElse(it)
			)
		}

	val javaPlatform = components.getByName("javaPlatform")
	the<PublishingExtension>().publications.named<MavenPublication>("maven") {
		from(javaPlatform)
		pom {
			withXml {
				val filteredContent = asString().replace("\\s*<scope>compile</scope>".toRegex(), "")
				asString().clear().append(filteredContent)
			}
		}
	}

	tasks.withType<GenerateMavenPom>().configureEach {
		doLast {
			val xml = destination.readText()
			require(xml.indexOf("<dependencies>") == xml.lastIndexOf("<dependencies>")) {
				"BOM must contain exactly one <dependencies> element but contained multiple:\n$destination"
			}
			require(xml.contains("<dependencyManagement>")) {
				"BOM must contain a <dependencyManagement> element:\n$destination"
			}
			require(!xml.contains("<scope>")) {
				"BOM must not contain <scope> elements:\n$destination"
			}
		}
	}
}

/**
 * The standalone console launcher: its shadow jar holds no module descriptors, merges the
 * configuration metadata of the engines, and adds the licenses and the list of the shaded
 * libraries. Its manifest names the version of each engine.
 */
internal fun Project.configureStandaloneConsoleLauncher() {
	pluginManager.apply("java-library")
	pluginManager.apply("com.gradleup.shadow")

	// The `shadow {}` block of the project has set up the shadow jar.
	val shadowedClasspath = configurations.named("shadowedClasspath")

	val shadowedArtifactsFile = tasks.register<WriteArtifactsFile>("shadowedArtifactsFile") {
		from(shadowedClasspath)
		outputFile.set(layout.buildDirectory.file("shadowed-artifacts"))
	}
	val extractThirdPartyLicenses = tasks.register<Sync>("extractThirdPartyLicenses") {
		from(withArchiveOperations { ops -> shadowedClasspath.flatMap { it.elements }.map { it.map(ops::zipTree) } })
		into(layout.buildDirectory.dir("thirdPartyLicenses"))
		include("LICENSE.txt")
		include("LICENSE-junit.txt")
		include("META-INF/LICENSE-*")
		exclude("META-INF/LICENSE-notice.md")
		eachFile {
			val fileName = relativePath.lastName
			relativePath = RelativePath(true, when (fileName) {
				"LICENSE.txt" -> "LICENSE-hamcrest"
				"LICENSE-junit.txt" -> "LICENSE-junit4"
				else -> fileName
			})
		}
		includeEmptyDirs = false
	}
	val projectName = name
	val projectVersion = version
	tasks.named<ShadowJar>("shadowJar") {
		// https://github.com/junit-team/junit-framework/issues/2557
		// exclude compiled module declarations from any source (e.g. /*, /META-INF/versions/N/*)
		exclude("**/module-info.class")
		transform(ConfigurationMetadataMergingTransformer::class.java) {
			resource.set("META-INF/junit-platform-configuration-metadata.json")
		}
		// https://github.com/junit-team/junit-framework/issues/761
		// prevent duplicates, add 3rd-party licenses explicitly
		exclude("**/COPYRIGHT*")
		exclude("META-INF/LICENSE*")
		exclude("LICENSE*.txt") // JUnit 4 and Hamcrest
		from(extractThirdPartyLicenses) {
			into("META-INF")
		}
		from(shadowedArtifactsFile) {
			into("META-INF")
		}

		duplicatesStrategy = DuplicatesStrategy.INCLUDE
		failOnDuplicateEntries.set(true)

		manifest.apply {
			attributes(mapOf(
				"Specification-Title" to projectName,
				"Implementation-Title" to projectName,
				// Generate test engine version information in single shared manifest file.
				// Pattern of key and value: `"Engine-Version-{YourTestEngine#getId()}": "47.11"`
				"Engine-Version-junit-jupiter" to projectVersion,
				"Engine-Version-junit-vintage" to projectVersion,
			))
		}
	}
}
