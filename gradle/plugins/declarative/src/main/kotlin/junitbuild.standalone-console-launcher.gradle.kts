// Build logic of the standalone console launcher, moved from its build script.
import junitbuild.extensions.withArchiveOperations
import junitbuild.java.WriteArtifactsFile
import junitbuild.shadow.ConfigurationMetadataMergingTransformer

plugins {
	`java-library`
	id("com.gradleup.shadow")
}

// Reads the version catalog, which the accessor generation of precompiled scripts lacks.
apply(plugin = "junitbuild.shadow-conventions")
val shadowedClasspath = configurations.named("shadowedClasspath")

tasks {
	val shadowedArtifactsFile = register("shadowedArtifactsFile", WriteArtifactsFile::class) {
		from(shadowedClasspath)
		outputFile = layout.buildDirectory.file("shadowed-artifacts")
	}
	val extractThirdPartyLicenses = register("extractThirdPartyLicenses", Sync::class) {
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
	shadowJar {
		// https://github.com/junit-team/junit-framework/issues/2557
		// exclude compiled module declarations from any source (e.g. /*, /META-INF/versions/N/*)
		exclude("**/module-info.class")
		transform(ConfigurationMetadataMergingTransformer::class.java) {
			resource = "META-INF/junit-platform-configuration-metadata.json"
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
		failOnDuplicateEntries = true

		manifest.apply {
			attributes(mapOf(
					"Specification-Title" to project.name,
					"Implementation-Title" to project.name,
					// Generate test engine version information in single shared manifest file.
					// Pattern of key and value: `"Engine-Version-{YourTestEngine#getId()}": "47.11"`
					"Engine-Version-junit-jupiter" to project.version,
					"Engine-Version-junit-vintage" to project.version,
			))
		}
	}
}
