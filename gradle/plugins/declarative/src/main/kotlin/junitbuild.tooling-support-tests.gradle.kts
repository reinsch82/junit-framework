// Build logic of the tooling support tests, moved from their build script.
import junitbuild.extensions.capitalized
import junitbuild.extensions.dependencyFromLibs
import junitbuild.extensions.javaModuleName
import junitbuild.extensions.mavenizedProjects
import junitbuild.publishing.TEMP_MAVEN_REPO_ATTRIBUTE
import junitbuild.publishing.TEMP_MAVEN_REPO_ATTRIBUTE_VALUE
import junitbuild.extensions.modularProjects
import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import org.gradle.kotlin.dsl.support.listFilesOrdered

plugins {
	`java-library`
	checkstyle
	id("com.diffplug.spotless")
	id("junitbuild.build-parameters")
}

// The reaction of `junitProject` has applied the convention plugins.
val javaLibrary = the<JavaLibraryExtension>()

spotless {
	java {
		target(files(project.java.sourceSets.map { it.allJava }), "projects/**/*.java")
		fileTree("projects/junit-start") {
			include("**/*.java")
		}.forEach { file ->
			suppressLintsFor { // due to compact source files and module imports
				path = file.toRelativeString(project.projectDir).replace('\\', '/')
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
		attribute(Category.CATEGORY_ATTRIBUTE, named(Category.VERIFICATION))
		attribute(VerificationType.VERIFICATION_TYPE_ATTRIBUTE, named(VerificationType.MAIN_SOURCES))
	}
}

dependencies {
	mavenDistribution(dependencyFromLibs("maven")) {
		artifact {
			classifier = "bin"
			type = "zip"
			isTransitive = false
		}
	}

	tempMavenRepo(project(":junit-bom"))
	mavenizedProjects.forEach { tempMavenRepo(it) }

	modularProjects.forEach { moduleSourceDirs(it) }
}

val mavenDistributionDir = layout.buildDirectory.dir("maven-distribution")

val unzipMavenDistribution = tasks.register("unzipMavenDistribution", Sync::class) {
	from(zipTree(mavenDistributionClasspath.flatMap { d -> d.elements.map { e -> e.single() } }))
	into(mavenDistributionDir)
}

val normalizeMavenRepo = tasks.register("normalizeMavenRepo", Sync::class) {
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

val archUnit = testing.suites.register("archUnit", JvmTestSuite::class) {
	dependencies {
		modularProjects.forEach {
			implementation(project(it.path))
		}
	}

	targets {
		all {
			testTask.configure {
				useJUnitPlatform()
				(options as JUnitPlatformOptions).apply {
					includeEngines("archunit")
					excludeEngines("junit-jupiter")
				}
				develocity {
					testRetry.maxRetries = 0
					testDistribution.enabled = false
					predictiveTestSelection.enabled = false
				}
			}
		}
	}
}

val graalVmTest = testing.suites.register("graalVmTest", JvmTestSuite::class) {
	targets {
		all {
			testTask.configure {
				configureToolingSupportTests()
				val graalVmHomePattern = "GRAALVM_\\d+_HOME".toRegex()
				val graalVmHomePresent = providers.environmentVariablesPrefixedBy("GRAALVM_")
					.map { it.keys.any { name -> name.matches(graalVmHomePattern) } }
				onlyIf("a GRAALVM_<version>_HOME environment variable is set") { graalVmHomePresent.get() }
			}
		}
	}
}

tasks.compileJava {
	options.errorprone {
		disableAllChecks = true
	}
}

listOf(archUnit, graalVmTest).forEach { suite ->
	tasks.named<Checkstyle>("checkstyle${suite.name.capitalized()}").configure {
		config = resources.text.fromFile(checkstyle.configDirectory.file("checkstyleTest.xml"))
	}
}

tasks.check {
	dependsOn(archUnit, graalVmTest)
}

testing.suites.named<JvmTestSuite>("test") {
	targets {
		all {
			testTask.configure {
				shouldRunAfter(archUnit)
				configureToolingSupportTests()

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

				jvmArgumentProviders += JavaHomeDir(project, 17, develocity.testDistribution.enabled)
			}
		}
	}
}

fun Test.configureToolingSupportTests() {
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
	jvmArgumentProviders += JavaHomeDir(project, gradleJavaVersion, develocity.testDistribution.enabled)
	systemProperty("gradle.java.version", gradleJavaVersion)
}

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

class JavaHomeDir(project: Project, @Input val version: Int, testDistributionEnabled: Provider<Boolean>) : CommandLineArgumentProvider {

	@Internal
	val javaLauncher: Property<JavaLauncher> = project.objects.property<JavaLauncher>()
			.value(project.provider {
				try {
					project.javaToolchains.launcherFor {
						languageVersion = JavaLanguageVersion.of(version)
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

class JarPath(project: Project, configuration: Configuration, @Input val key: String = configuration.name) : CommandLineArgumentProvider {
	@get:Classpath
	val files: ConfigurableFileCollection = project.objects.fileCollection().from(configuration)

	override fun asArguments() = listOf("-D${key}=${files.asPath}")
}

class MavenDistribution(project: Project, sourceTask: TaskProvider<*>, distributionDir: Provider<Directory>) : CommandLineArgumentProvider {
	@InputDirectory
	@PathSensitive(RELATIVE)
	val mavenDistribution: DirectoryProperty = project.objects.directoryProperty()
		.fileProvider(project.files(distributionDir).builtBy(sourceTask).elements.map { it.single().asFile.listFilesOrdered().single() })

	override fun asArguments() = listOf("-DmavenDistribution=${mavenDistribution.get().asFile.absolutePath}")
}

class ModuleSourcePath(
	@get:Input val moduleName: String,
	@get:Internal val dirs: FileCollection // already tracked indirectly
) : CommandLineArgumentProvider {
	override fun asArguments() =
		listOf("-Djunit.moduleSourcePath.${moduleName}=${dirs.filter { it.exists() }.asPath}")
}
