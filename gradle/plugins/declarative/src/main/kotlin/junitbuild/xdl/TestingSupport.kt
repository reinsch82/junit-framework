package junitbuild.xdl

import buildparameters.BuildParametersExtension
import com.gradle.develocity.agent.gradle.internal.test.PredictiveTestSelectionConfigurationInternal
import com.gradle.develocity.agent.gradle.test.DevelocityTestConfiguration
import com.gradle.develocity.agent.gradle.test.PredictiveTestSelectionMode
import junitbuild.deps.ByteBuddyAlignmentRule
import junitbuild.extensions.bundleFromLibs
import junitbuild.extensions.dependencyFromLibs
import junitbuild.extensions.trackOperationSystemAsInput
import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.attributes.Bundling
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED
import org.gradle.internal.os.OperatingSystem
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType
import org.gradle.process.CommandLineArgumentProvider
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The test conventions of the build, for the block `testing {}` and for the roots whose projects
 * always hold tests: JUnit Jupiter with the test libraries of the build, retries and Test
 * Distribution on Develocity, the Open Test Reporting files and their HTML report, and the Mockito
 * agent.
 */
internal fun Project.configureTesting() {
	pluginManager.apply("java-library")
	pluginManager.apply("junitbuild.build-parameters")
	val buildParameters = the<BuildParametersExtension>()

	val javaAgent = configurations.dependencyScope("javaAgent")
	val javaAgentClasspath = configurations.resolvable("javaAgentClasspath") {
		extendsFrom(javaAgent.get())
	}

	val openTestReportingCli = configurations.dependencyScope("openTestReportingCli")
	val openTestReportingCliClasspath = configurations.resolvable("openTestReportingCliClasspath") {
		extendsFrom(openTestReportingCli.get())
		attributes {
			// Avoid using the shadowed variant of junit-platform-reporting
			attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling::class.java, Bundling.EXTERNAL))
		}
	}

	val hideReportOutput = buildParameters.testing.hideOpenTestReportHtmlGeneratorOutput
	val generateOpenTestHtmlReport = tasks.register<JavaExec>("generateOpenTestHtmlReport") {
		mustRunAfter(tasks.withType<Test>())
		mainModule.set("org.opentest4j.reporting.cli")
		modularity.inferModulePath.set(true)
		args("html-report")
		classpath(openTestReportingCliClasspath)
		argumentProviders += objects.newInstance<HtmlReportParameters>().apply {
			eventXmlFiles.from(tasks.withType<Test>().map {
				objects.fileTree()
					.from(it.reports.junitXml.outputLocation)
					.include("junit-*/open-test-report.xml")
			})
			outputLocation.set(layout.buildDirectory.file("reports/open-test-report.html"))
		}
		if (hideReportOutput) {
			doFirst {
				(this as JavaExec).standardOutput = OutputStream.nullOutputStream()
			}
		}
		outputs.cacheIf { true }
	}

	tasks.withType<Test>().configureEach {
		useJUnitPlatform {
			includeEngines("junit-jupiter")
		}
		include("**/*Test.class", "**/*Tests.class")
		testLogging {
			events = setOf(FAILED)
			exceptionFormat = FULL

			info {
				events = TestLogEvent.entries.toSet()
				showStandardStreams = true
			}
		}
		extensions.configure<DevelocityTestConfiguration> {
			testRetry {
				maxRetries.convention(buildParameters.testing.retries.orElse(if (buildParameters.ci) 2 else 0))
			}
			testDistribution {
				enabled.convention(buildParameters.junit.develocity.testDistribution.enabled && (!buildParameters.ci || !System.getenv("DEVELOCITY_ACCESS_KEY").isNullOrBlank()))
				maxLocalExecutors.convention(buildParameters.junit.develocity.testDistribution.maxLocalExecutors)
				maxRemoteExecutors.convention(buildParameters.junit.develocity.testDistribution.maxRemoteExecutors)
				if (buildParameters.ci) {
					when {
						OperatingSystem.current().isLinux -> requirements.add("os=linux")
						OperatingSystem.current().isWindows -> requirements.add("os=windows")
						OperatingSystem.current().isMacOsX -> requirements.add("os=macos")
					}
				}
			}
			predictiveTestSelection {
				enabled.convention(buildParameters.junit.develocity.predictiveTestSelection.enabled)

				if (buildParameters.junit.develocity.predictiveTestSelection.selectRemainingTests) {
					mode.convention(PredictiveTestSelectionMode.REMAINING_TESTS)
				}

				// Ensure PTS works when publishing Build Scans to scans.gradle.com
				this as PredictiveTestSelectionConfigurationInternal
				server.set(uri("https://develocity.junit.org"))

				mergeCodeCoverage.set(true)
			}
		}
		systemProperty("java.util.logging.manager", "org.apache.logging.log4j.jul.LogManager")
		// https://github.com/gradle/gradle/issues/30554
		systemProperty("log4j2.julLoggerAdapter", "org.apache.logging.log4j.jul.CoreLoggerAdapter")
		// Avoid overhead (see https://logging.apache.org/log4j/2.x/manual/jmx.html#enabling-jmx)
		systemProperty("log4j2.disableJmx", "true")
		// https://github.com/raphw/byte-buddy/issues/1803
		systemProperty("net.bytebuddy.safe", true)
		// Required until ASM officially supports the JDK 14
		systemProperty("net.bytebuddy.experimental", true)
		if (buildParameters.testing.enableJFR) {
			jvmArgs(
				"-XX:+UnlockDiagnosticVMOptions",
				"-XX:+DebugNonSafepoints",
				"-XX:StartFlightRecording=filename=${reports.junitXml.outputLocation.get()},dumponexit=true,settings=profile.jfc",
				"-XX:FlightRecorderOptions=stackdepth=1024"
			)
		}
		systemProperty("junit.platform.execution.dryRun.enabled", buildParameters.testing.dryRun)

		// Track OS as input so that tests are executed on all configured operating systems on CI
		trackOperationSystemAsInput()

		// Avoid passing unnecessary environment variables to the JVM (from GitHub Actions)
		if (buildParameters.ci) {
			environment.remove("RUNNER_TEMP")
			environment.remove("GITHUB_ACTION")
		}

		val reportDir = reports.junitXml.outputLocation
		jvmArgumentProviders += CommandLineArgumentProvider {
			listOf(
				"-Djunit.platform.reporting.open.xml.enabled=true",
				"-Djunit.platform.reporting.open.xml.git.enabled=true",
				"-Djunit.platform.reporting.output.dir=${reportDir.get().asFile.absolutePath}/junit-{uniqueNumber}",
			)
		}
		systemProperty("junit.platform.output.capture.stdout", "true")
		systemProperty("junit.platform.output.capture.stderr", "true")
		systemProperty("junit.platform.discovery.issue.severity.critical", "info")

		jvmArgumentProviders += objects.newInstance<JavaAgentArgumentProvider>().apply {
			classpath.from(javaAgentClasspath)
		}
		jvmArgs("-Xshare:off") // https://github.com/mockito/mockito/issues/3111

		doFirst {
			deleteOpenTestReportingDirectories((this as Test).reports.junitXml.outputLocation.asFile.get())
		}

		finalizedBy(generateOpenTestHtmlReport)
	}

	val deps = dependencies
	deps.components.all(ByteBuddyAlignmentRule::class.java)

	deps.constraints.add("testImplementation", dependencyFromLibs("byteBuddy"))
	deps.constraints.add("testImplementation", "com.google.guava:guava") {
		version {
			require("33.7.2-jre")
		}
		because("Workaround for CVE-2026-102554")
	}

	deps.add("testImplementation", deps.platform(dependencyFromLibs("mockito-bom")))
	deps.add("testImplementation", dependencyFromLibs("assertj"))
	deps.add("testImplementation", dependencyFromLibs("mockito-junit-jupiter"))
	deps.add("testImplementation", dependencyFromLibs("testingAnnotations"))
	deps.add("testImplementation", deps.project(mapOf("path" to ":junit-jupiter")))

	deps.add("testRuntimeOnly", deps.project(mapOf("path" to ":junit-platform-launcher")))
	deps.add("testRuntimeOnly", deps.project(mapOf("path" to ":junit-platform-reporting")))

	deps.add("testRuntimeOnly", bundleFromLibs("log4j"))
	deps.addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>("testRuntimeOnly", dependencyFromLibs("openTestReporting-events")) {
		because("it's required to run tests via IntelliJ which does not consumed the shadowed jar of junit-platform-reporting")
	}

	deps.add("openTestReportingCli", dependencyFromLibs("openTestReporting-cli"))
	deps.add("openTestReportingCli", deps.project(mapOf("path" to ":junit-platform-reporting")))
	deps.addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>("openTestReportingCli", deps.platform(dependencyFromLibs("log4j-bom"))) {
		because("Workaround for CVE-2025-68161")
	}

	deps.add("javaAgent", deps.platform(dependencyFromLibs("mockito-bom")))
	deps.addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>("javaAgent", dependencyFromLibs("mockito-core")) {
		isTransitive = false
	}
}

/** Deletes the Open Test Reporting files of an earlier run, in the `junit-*` folders of [reportDir]. */
private fun deleteOpenTestReportingDirectories(reportDir: java.io.File) {
	reportDir.listFiles { _, name -> name.startsWith("junit-") }?.forEach { dir ->
		Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
			override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
				return deleteIfExistsAndContinue(file)
			}

			override fun postVisitDirectory(dir: Path, ex: IOException?): FileVisitResult {
				if (ex is NoSuchFileException) {
					return FileVisitResult.CONTINUE
				}
				if (ex != null) {
					throw ex
				}
				return deleteIfExistsAndContinue(dir)
			}

			private fun deleteIfExistsAndContinue(dir: Path): FileVisitResult {
				Files.deleteIfExists(dir)
				return FileVisitResult.CONTINUE
			}

			override fun visitFileFailed(file: Path, ex: IOException): FileVisitResult {
				if (ex is NoSuchFileException) {
					return FileVisitResult.CONTINUE
				}
				throw ex
			}
		})
	}
}

abstract class HtmlReportParameters : CommandLineArgumentProvider {

	@get:InputFiles
	@get:PathSensitive(RELATIVE)
	@get:SkipWhenEmpty
	abstract val eventXmlFiles: ConfigurableFileCollection

	@get:OutputFile
	abstract val outputLocation: RegularFileProperty

	override fun asArguments() = listOf("--output", outputLocation.get().asFile.absolutePath) +
			eventXmlFiles.map { it.absolutePath }.toList()
}

abstract class JavaAgentArgumentProvider : CommandLineArgumentProvider {

	@get:Classpath
	abstract val classpath: ConfigurableFileCollection

	override fun asArguments() = listOf("-javaagent:${classpath.singleFile.absolutePath}")
}
