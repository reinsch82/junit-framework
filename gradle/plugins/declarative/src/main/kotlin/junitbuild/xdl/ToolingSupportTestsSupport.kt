package junitbuild.xdl

import JavaLibraryExtension
import com.diffplug.gradle.spotless.SpotlessExtension
import com.gradle.develocity.agent.gradle.test.DevelocityTestConfiguration
import junitbuild.extensions.capitalized
import junitbuild.extensions.dependencyFromLibs
import junitbuild.extensions.javaModuleName
import junitbuild.extensions.mavenizedProjects
import junitbuild.extensions.modularProjects
import junitbuild.publishing.TEMP_MAVEN_REPO_ATTRIBUTE
import junitbuild.publishing.TEMP_MAVEN_REPO_ATTRIBUTE_VALUE
import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.VerificationType
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.property
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.support.listFilesOrdered
import org.gradle.kotlin.dsl.the
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.testing.base.TestingExtension
import java.io.File

/**
 * The tooling support tests: they build sample projects with Maven, Gradle and Ant against the
 * published libraries, and run ArchUnit and GraalVM tests. The tasks get the published libraries,
 * the Maven distribution, the module sources and the Java homes as system properties.
 */
internal fun Project.configureToolingSupportTests() {
	pluginManager.apply("java-library")
	pluginManager.apply("checkstyle")
	pluginManager.apply("com.diffplug.spotless")
	pluginManager.apply("junitbuild.build-parameters")

	// The reaction of the root has applied the conventions.
	the<JavaLibraryExtension>()

	val sourceSets = the<org.gradle.api.tasks.SourceSetContainer>()
	val projectDir = projectDir
	configure<SpotlessExtension> {
		java {
			target(files(sourceSets.map { it.allJava }), "projects/**/*.java")
			fileTree("projects/junit-start") {
				include("**/*.java")
			}.forEach { file ->
				suppressLintsFor { // due to compact source files and module imports
					path = file.toRelativeString(projectDir).replace('\\', '/')
				}
			}
		}
		format("moduleAndPackageInfo") {
			target("projects/**/module-info.java", "projects/**/package-info.java")
		}
		kotlin {
			target("projects/**/*.kt")
		}
		format("projects") {
			target("projects/**/*.gradle.kts", "projects/**/*.md")
			trimTrailingWhitespace()
			endWithNewline()
		}
	}

	val thirdPartyJars = configurations.dependencyScope("thirdPartyJars")
	val thirdPartyJarsClasspath = configurations.resolvable("thirdPartyJarsClasspath") {
		extendsFrom(thirdPartyJars.get())
	}
	val antJars = configurations.dependencyScope("antJars")
	val antJarsClasspath = configurations.resolvable("antJarsClasspath") {
		extendsFrom(antJars.get())
	}
	val mavenDistribution = configurations.dependencyScope("mavenDistribution")
	val mavenDistributionClasspath = configurations.resolvable("mavenDistributionClasspath") {
		extendsFrom(mavenDistribution.get())
	}
	val tempMavenRepo = configurations.dependencyScope("tempMavenRepo")
	val allTempMavenRepos = configurations.resolvable("tempMavenRepoClasspath") {
		extendsFrom(tempMavenRepo.get())
		attributes {
			attribute(TEMP_MAVEN_REPO_ATTRIBUTE, TEMP_MAVEN_REPO_ATTRIBUTE_VALUE)
		}
	}
	val moduleSourceDirs = configurations.dependencyScope("moduleSourceDirs")
	val moduleSourceDirsPath = configurations.resolvable("moduleSourceDirsPath") {
		extendsFrom(moduleSourceDirs.get())
		isTransitive = false
		attributes {
			attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.VERIFICATION))
			attribute(VerificationType.VERIFICATION_TYPE_ATTRIBUTE, objects.named(VerificationType::class.java, VerificationType.MAIN_SOURCES))
		}
	}

	val deps = dependencies
	deps.addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>("mavenDistribution", dependencyFromLibs("maven")) {
		artifact {
			classifier = "bin"
			type = "zip"
		}
		isTransitive = false
	}
	deps.add("tempMavenRepo", deps.project(mapOf("path" to ":junit-bom")))
	mavenizedProjects.forEach { deps.add("tempMavenRepo", it) }
	modularProjects.forEach { deps.add("moduleSourceDirs", it) }

	val mavenDistributionDir = layout.buildDirectory.dir("maven-distribution")

	val unzipMavenDistribution = tasks.register<Sync>("unzipMavenDistribution") {
		from(zipTree(mavenDistributionClasspath.flatMap { d -> d.elements.map { e -> e.single() } }))
		into(mavenDistributionDir)
	}

	val normalizeMavenRepo = tasks.register<Sync>("normalizeMavenRepo") {
		from(allTempMavenRepos) {
			exclude("**/maven-metadata.xml*")
			exclude("**/*.md5")
			exclude("**/*.sha*")
			exclude("**/*.module")
		}
		from(allTempMavenRepos) {
			include("**/*.module")
			val regex = "\"(sha\\d+|md5|size)\": (?:\".+\"|\\d+)(,)?".toRegex()
			filter { line -> regex.replace(line, "\"normalized-$1\": \"normalized-value\"$2") }
		}
		rename("(.*\\W)\\d{8}\\.\\d{6}-\\d+(\\W.*)", "$1SNAPSHOT$2")
		into(layout.buildDirectory.dir("normalized-repo"))
		duplicatesStrategy = DuplicatesStrategy.FAIL
	}

	val rootDir = rootDir
	fun Test.configureToolingSupportTest() {
		// Opt-out via system property: '-Dplatform.tooling.support.tests.enabled=false'
		enabled = System.getProperty("platform.tooling.support.tests.enabled")?.toBoolean() ?: true

		// The following if-block is necessary since Gradle will otherwise
		// always publish all mavenizedProjects even if this test task
		// is not executed.
		if (enabled) {
			dependsOn(normalizeMavenRepo)
			jvmArgumentProviders += MavenRepo(project, normalizeMavenRepo.map { it.destinationDir })
		}
		environment.remove("JAVA_TOOL_OPTIONS")

		inputs.apply {
			dir("projects").withPathSensitivity(RELATIVE)
			file("${rootDir}/gradle.properties").withPathSensitivity(RELATIVE)
			file("${rootDir}/settings.gradle.xdl").withPathSensitivity(RELATIVE)
			file("${rootDir}/gradlew").withPathSensitivity(RELATIVE)
			file("${rootDir}/gradlew.bat").withPathSensitivity(RELATIVE)
			dir("${rootDir}/gradle/wrapper").withPathSensitivity(RELATIVE)
		}

		// Disable capturing output since parallel execution is enabled and output of
		// external processes happens on non-test threads which can't reliably be
		// attributed to the test that started the process.
		systemProperty("junit.platform.output.capture.stdout", "false")
		systemProperty("junit.platform.output.capture.stderr", "false")

		systemProperty("junit.moduleDirectories", modularProjects.map { it.name }.joinToString(","))

		val gradleJavaVersion = JavaVersion.current().majorVersion.toInt()
		jvmArgumentProviders += JavaHomeDir(project, gradleJavaVersion, the<DevelocityTestConfiguration>().testDistribution.enabled)
		systemProperty("gradle.java.version", gradleJavaVersion)
	}

	val suites = the<TestingExtension>().suites
	val archUnit = suites.register<JvmTestSuite>("archUnit") {
		dependencies {
			modularProjects.forEach {
				implementation.add(project(it.path))
			}
		}

		targets.all {
			testTask.configure {
				useJUnitPlatform()
				(options as JUnitPlatformOptions).apply {
					includeEngines("archunit")
					excludeEngines("junit-jupiter")
				}
				the<DevelocityTestConfiguration>().apply {
					testRetry.maxRetries.set(0)
					testDistribution.enabled.set(false)
					predictiveTestSelection.enabled.set(false)
				}
			}
		}
	}

	val graalVmTest = suites.register<JvmTestSuite>("graalVmTest") {
		targets.all {
			testTask.configure {
				configureToolingSupportTest()
				val graalVmHomePattern = "GRAALVM_\\d+_HOME".toRegex()
				val graalVmHomePresent = providers.environmentVariablesPrefixedBy("GRAALVM_")
					.map { it.keys.any { name -> name.matches(graalVmHomePattern) } }
				onlyIf("a GRAALVM_<version>_HOME environment variable is set") { graalVmHomePresent.get() }
			}
		}
	}

	tasks.named<JavaCompile>("compileJava") {
		options.errorprone {
			disableAllChecks.set(true)
		}
	}

	val testRules = resources.text.fromFile(the<CheckstyleExtension>().configDirectory.file("checkstyleTest.xml"))
	listOf(archUnit, graalVmTest).forEach { suite ->
		tasks.named<Checkstyle>("checkstyle${suite.name.capitalized()}").configure {
			config = testRules
		}
	}

	tasks.named("check") {
		dependsOn(archUnit, graalVmTest)
	}

	suites.named<JvmTestSuite>("test") {
		targets.all {
			testTask.configure {
				shouldRunAfter(archUnit)
				configureToolingSupportTest()

				jvmArgumentProviders += JarPath(project, thirdPartyJarsClasspath.get(), "thirdPartyJars")
				jvmArgumentProviders += JarPath(project, antJarsClasspath.get(), "antJars")
				jvmArgumentProviders += MavenDistribution(project, unzipMavenDistribution, mavenDistributionDir)

				systemProperty("junit.modules", modularProjects.map { it.javaModuleName }.joinToString(","))

				modularProjects.forEach { project ->
					jvmArgumentProviders += ModuleSourcePath(
						project.javaModuleName,
						moduleSourceDirsPath.get().incoming.artifactView {
							componentFilter { it is ProjectComponentIdentifier && it.projectPath == project.path }
						}.files
					)
				}

				inputs.apply {
					dir("${rootDir}/documentation/src/main").withPathSensitivity(RELATIVE)
					dir("${rootDir}/documentation/src/test").withPathSensitivity(RELATIVE)
				}

				jvmArgumentProviders += JavaHomeDir(project, 17, the<DevelocityTestConfiguration>().testDistribution.enabled)
			}
		}
	}
}

/** The normalized Maven repository with the published libraries, as `-Dmaven.repo`. */
class MavenRepo(project: Project, @get:Internal val repoDir: Provider<File>) : CommandLineArgumentProvider {

	// Track jars and non-jars separately to benefit from runtime classpath normalization
	// which ignores timestamp manifest attributes.

	@InputFiles
	@Classpath
	val jarFiles: ConfigurableFileTree = project.fileTree(repoDir) {
		include("**/*.jar")
	}

	@InputFiles
	@PathSensitive(RELATIVE)
	val nonJarFiles: ConfigurableFileTree = project.fileTree(repoDir) {
		exclude("**/*.jar")
	}

	override fun asArguments() = listOf("-Dmaven.repo=${repoDir.get().absolutePath}")
}

/** The home of a JDK of [version], as `-Djava.home.<version>`, when tests run locally. */
class JavaHomeDir(project: Project, @Input val version: Int, testDistributionEnabled: Provider<Boolean>) : CommandLineArgumentProvider {

	@Internal
	val javaLauncher: Property<JavaLauncher> = project.objects.property<JavaLauncher>()
			.value(project.provider {
				try {
					project.extensions.getByType(JavaToolchainService::class.java).launcherFor {
						languageVersion.set(JavaLanguageVersion.of(version))
					}.get()
				} catch (e: Exception) {
					null
				}
			})

	@Internal
	val enabled: Property<Boolean> = project.objects.property<Boolean>().convention(testDistributionEnabled.map { !it })

	override fun asArguments(): List<String> {
		if (!enabled.get()) {
			return emptyList()
		}
		val metadata = javaLauncher.map { it.metadata }
		val javaHome = metadata.map { it.installationPath.asFile.absolutePath }.orNull
		return javaHome?.let { listOf("-Djava.home.$version=$it") } ?: emptyList()
	}
}

/** The jars of a configuration, as `-D<key>`. */
class JarPath(project: Project, configuration: Configuration, @Input val key: String = configuration.name) : CommandLineArgumentProvider {
	@get:Classpath
	val files: ConfigurableFileCollection = project.objects.fileCollection().from(configuration)

	override fun asArguments() = listOf("-D${key}=${files.asPath}")
}

/** The unpacked Maven distribution, as `-DmavenDistribution`. */
class MavenDistribution(project: Project, sourceTask: TaskProvider<*>, distributionDir: Provider<Directory>) : CommandLineArgumentProvider {
	@InputDirectory
	@PathSensitive(RELATIVE)
	val mavenDistribution: DirectoryProperty = project.objects.directoryProperty()
		.fileProvider(project.files(distributionDir).builtBy(sourceTask).elements.map { it.single().asFile.listFilesOrdered().single() })

	override fun asArguments() = listOf("-DmavenDistribution=${mavenDistribution.get().asFile.absolutePath}")
}

/** The source folders of a module, as `-Djunit.moduleSourcePath.<module>`. */
class ModuleSourcePath(
	@get:Input val moduleName: String,
	@get:Internal val dirs: FileCollection // already tracked indirectly
) : CommandLineArgumentProvider {
	override fun asArguments() =
		listOf("-Djunit.moduleSourcePath.${moduleName}=${dirs.filter { it.exists() }.asPath}")
}
