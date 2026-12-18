package junitbuild.xdl

import JavaLibraryExtension
import com.gradle.develocity.agent.gradle.test.DevelocityTestConfiguration
import junitbuild.extensions.capitalized
import junitbuild.extensions.mavenizedProjects
import org.gradle.api.Project
import org.gradle.api.plugins.JavaBasePlugin
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.GroovyCompile
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.internal.os.OperatingSystem
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType
import org.gradle.plugins.ide.eclipse.model.EclipseModel
import org.gradle.testing.base.TestingExtension

// The build logic of single test projects. It is logic and one-off workarounds, so it has no
// fields in the schema.

/**
 * The Vintage engine: the Groovy 2 workarounds of its Spock tests, and the task
 * `testWithoutJUnit4`, which runs the tags `missing-junit4` without JUnit 4 on the classpath.
 */
internal fun Project.configureVintageEngine() {
	pluginManager.apply("java-library")
	pluginManager.apply("java-test-fixtures")
	pluginManager.apply("groovy")
	pluginManager.apply("eclipse")

	val javaToolchains = the<JavaToolchainService>()
	tasks.withType<GroovyCompile>().named { it == "compileTestFixturesGroovy" }.configureEach {
		javaLauncher.set(javaToolchains.launcherFor {
			// Groovy 2.x (used for Spock tests) does not run on more recent JDKs
			languageVersion.set(JavaLanguageVersion.of(17))
		})
	}

	val test = the<TestingExtension>().suites.named<JvmTestSuite>("test")
	val testWithoutJUnit4 = tasks.register<Test>("testWithoutJUnit4") {
		(options as JUnitPlatformOptions).apply {
			includeTags("missing-junit4")
		}
		setIncludes(listOf("**/JUnit4VersionCheckTests.class"))
		testClassesDirs = files(test.map { it.sources.output.classesDirs })
		classpath = files(test.map { it.sources.runtimeClasspath }).filter {
			!it.name.startsWith("junit-4")
		}
	}
	tasks.withType<Test>().named { it != testWithoutJUnit4.name }.configureEach {
		(options as JUnitPlatformOptions).apply {
			excludeTags("missing-junit4")
		}
	}
	tasks.withType<Test>().configureEach {
		// Workaround for Groovy 2.5
		jvmArgs("--add-opens", "java.base/java.lang=ALL-UNNAMED")
		jvmArgs("--add-opens", "java.base/java.util=ALL-UNNAMED")
	}
	tasks.named("check") {
		dependsOn(testWithoutJUnit4)
	}

	the<EclipseModel>().classpath {
		// Avoid exposing test resources to dependent projects
		containsTestFixtures.set(false)
	}
}

/** The Jupiter tests read their resources and the version of the build. */
internal fun Project.configureJupiterTests() {
	pluginManager.apply("java-library")

	val version = version
	tasks.named<Test>("test") {
		inputs.dir("src/test/resources").withPathSensitivity(PathSensitivity.RELATIVE)
		systemProperty("developmentVersion", version)
	}
}

/**
 * The platform tests: the source set `processStarter`, which other tests start as a process, and
 * the task `testWoodstox`, which runs the reporting tests with Woodstox as the XML library.
 */
internal fun Project.configurePlatformTests() {
	pluginManager.apply("java-library")
	pluginManager.apply("checkstyle")

	val javaLibrary = the<JavaLibraryExtension>()
	val sourceSets = the<SourceSetContainer>()

	val sourceSet = sourceSets.create("processStarter") {
		java {
			srcDir("src/processStarter/java")
		}
	}

	the<JavaPluginExtension>().registerFeature(sourceSet.name) {
		usingSourceSet(sourceSet)
	}

	val woodstox = configurations.dependencyScope("woodstox")
	val testRuntimeClasspath = configurations.named("testRuntimeClasspath")
	val woodstoxRuntimeClasspath = configurations.resolvable("woodstoxRuntimeClasspath") {
		extendsFrom(testRuntimeClasspath.get())
		extendsFrom(woodstox.get())
	}

	val deps = dependencies
	mavenizedProjects.filter { it.path != ":junit-platform-console-standalone" }.forEach {
		// Add all projects to the classpath for tests using classpath scanning
		deps.add("testRuntimeOnly", it)
	}

	tasks.withType<Test>().configureEach {
		useJUnitPlatform {
			excludeTags("exclude")
		}
		jvmArgs("-Xmx1g")
		the<DevelocityTestConfiguration>().apply {
			testDistribution {
				// Retry in a new JVM on Windows to improve chances of successful retries when
				// cached resources are used (e.g. in ClasspathScannerTests)
				retryInSameJvm.set(!OperatingSystem.current().isWindows)
			}
		}
	}
	tasks.named<Test>("test") {
		// Additional inputs for remote execution with Test Distribution
		inputs.dir("src/test/resources").withPathSensitivity(PathSensitivity.RELATIVE)
	}
	val test = the<TestingExtension>().suites.named<JvmTestSuite>("test")
	val main = sourceSets.named("main")
	val testWoodstox = tasks.register<Test>("testWoodstox") {
		testClassesDirs = files(test.map { it.sources.output.classesDirs })
		classpath = files(main.map { it.output }) + files(test.map { it.sources.output }) + woodstoxRuntimeClasspath.get()
		group = JavaBasePlugin.VERIFICATION_GROUP
		setIncludes(listOf("**/org/junit/platform/reporting/**"))
	}
	tasks.named("check") {
		dependsOn(testWoodstox)
	}
	tasks.named<JavaCompile>(sourceSet.compileJavaTaskName) {
		options.release.set(javaLibrary.testJavaVersion.map { it.majorVersion.toInt() })
	}
	val mainRules = resources.text.fromFile(the<CheckstyleExtension>().configDirectory.file("checkstyleMain.xml"))
	tasks.named<Checkstyle>("checkstyle${sourceSet.name.capitalized()}") {
		config = mainRules
	}
}
