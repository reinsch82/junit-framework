import junitbuild.extensions.markerCoordinates

// Declarative (XDL) front end for the JUnit build: the schema under src/main/xdl defines what the
// build.gradle.xdl files may say, and the reactions apply the convention plugins of this build.
// Logic that only one project uses lives in the precompiled script plugins under src/main/kotlin.
plugins {
	`kotlin-dsl`
	id("xdl-gradle-plugin")
}

dependencies {
	implementation("junitbuild.base:dsl-extensions")
	implementation("junitbuild.base:build-parameters")
	implementation(projects.antora)
	implementation(projects.backwardCompatibility)
	implementation(projects.codeGenerator)
	implementation(projects.common)
	implementation(projects.javadoc)
	implementation(projects.publishing)
	implementation(libs.plugins.bnd.markerCoordinates)
	implementation(libs.plugins.develocity.markerCoordinates)
	implementation(libs.plugins.errorProne.markerCoordinates)
	implementation(libs.plugins.jmh.markerCoordinates)
	implementation(libs.plugins.kotlin.markerCoordinates)
	implementation(libs.plugins.nullaway.markerCoordinates)
	implementation(libs.plugins.plantuml.markerCoordinates)
	implementation(libs.plugins.shadow.markerCoordinates)
	implementation(libs.plugins.spotless.markerCoordinates)
	implementation(libs.plugins.spring.antora.markerCoordinates)
}

// Each test writes a small build configured in XDL and runs it with TestKit. The test builds use the
// plugins of this repository, from source, and run with the Gradle installation that runs this build,
// since only a Gradle with XDL reads `.gradle.xdl` files. The root project's `check` runs the tests.
testing {
	suites {
		val integTest by registering(JvmTestSuite::class) {
			useJUnitJupiter()
			dependencies {
				implementation(project())
				implementation(gradleTestKit())
				implementation(libs.assertj)
			}
			targets.configureEach {
				testTask.configure {
					val repositoryDir = layout.settingsDirectory.dir("../..")
					jvmArgumentProviders += objects.newInstance<IntegTestEnvironment>().apply {
						this.repositoryDir = repositoryDir
						gradleHome = File(gradle.gradleHomeDir!!.absolutePath)
						// The test builds share a Gradle user home that outlives `build/`, so that they do
						// not download and compile everything again on each run.
						testKitDir = gradle.gradleUserHomeDir.resolve("junit-declarative-testkit")
					}
					// The test builds read these files of the repository, and build the included builds
					// `gradle/base` and `gradle/plugins` from source. The test classpath covers the latter.
					inputs.files(
						repositoryDir.file("settings.gradle.xdl"),
						repositoryDir.file("gradle.properties"),
						repositoryDir.file("gradle/libs.versions.toml"),
					).withPropertyName("repositoryFiles").withPathSensitivity(PathSensitivity.RELATIVE)
					inputs.files(repositoryDir.dir("gradle/config"))
						.withPropertyName("config").withPathSensitivity(PathSensitivity.RELATIVE)
					inputs.files(repositoryDir.dir("gradle/base").asFileTree.matching {
						include("*/src/**", "*/build.gradle.kts", "settings.gradle.kts")
					}).withPropertyName("baseBuild").withPathSensitivity(PathSensitivity.RELATIVE)
				}
			}
		}
		tasks.named("check") {
			dependsOn(integTest)
		}
	}
}

/** The system properties that tell the tests where to find the repository and Gradle. */
abstract class IntegTestEnvironment : CommandLineArgumentProvider {

	@get:Internal
	abstract val repositoryDir: DirectoryProperty

	@get:Internal
	lateinit var gradleHome: File

	@get:Internal
	lateinit var testKitDir: File

	override fun asArguments() = listOf(
		"-Djunitbuild.repository.dir=${repositoryDir.get().asFile.canonicalPath}",
		"-Djunitbuild.gradle.home=${gradleHome.absolutePath}",
		"-Dorg.gradle.testkit.dir=${testKitDir.absolutePath}",
	)
}
