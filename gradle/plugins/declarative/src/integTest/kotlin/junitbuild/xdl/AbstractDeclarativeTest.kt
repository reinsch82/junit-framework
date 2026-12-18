package junitbuild.xdl

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

/**
 * The base class of the tests of the declarative plugin. A test writes a small build configured in
 * XDL, the test build, into [projectDir], and runs it with TestKit.
 *
 * The test build has the settings of this repository: the same settings plugins, from the
 * included builds `gradle/base` and `gradle/plugins` of the repository, and copies of
 * `gradle.properties`, the version catalog and `gradle/config`. It also has the project
 * `:junit-bom`, on which every library depends by default, and the [STUB_PROJECTS].
 *
 * In place of `junitbuild.project-layout`, which includes the projects of this repository, an init
 * script sets the published and the modular projects ([mavenized], [modular]). The same script
 * writes a [ProjectModel] of each project after its evaluation, which [model] reads. The tests check
 * what a block adds to a project, such as its tasks, not which plugin adds it.
 */
abstract class AbstractDeclarativeTest {

	@TempDir
	lateinit var projectDir: Path

	/** The projects that the test build publishes. The init script sets them, sorted. */
	val mavenized = mutableListOf(":junit-bom")

	/** The published projects that are Java modules. */
	val modular = mutableListOf<String>()

	@BeforeEach
	fun copyRepositoryFiles() {
		repositoryDir.resolve("gradle.properties").copyTo(file("gradle.properties"))
		repositoryDir.resolve("gradle/libs.versions.toml").copyTo(file("gradle/libs.versions.toml"))
		repositoryDir.resolve("gradle/config").copyRecursively(file("gradle/config"))
		file("junit-bom/build.gradle.xdl").writeText(
			"""
			junitBom {
			  description "Test BOM"
			  pomDescription "The BOM of the test build."
			}
			""".trimIndent()
		)
		STUB_PROJECTS.forEach {
			file("${it.removePrefix(":")}/build.gradle.xdl").writeText("junitLibrary {\n  description \"Stub\"\n}\n")
		}
	}

	/**
	 * Writes the settings of the test build, which includes `:junit-bom` and the projects
	 * [projects], and writes [content] as the build file of each project.
	 */
	fun writeBuild(vararg projects: Pair<String, String>) {
		file("settings.gradle.xdl").writeText(settings(projects.map { it.first }))
		projects.forEach { (path, content) ->
			file("${path.removePrefix(":").replace(':', '/')}/build.gradle.xdl").writeText(content.trimIndent())
		}
	}

	fun succeeds(vararg arguments: String): BuildResult = runner(*arguments).build()

	fun fails(vararg arguments: String): BuildResult = runner(*arguments).buildAndFail()

	/** Configures the project [path] and returns what the init script recorded about it. */
	fun model(path: String): ProjectModel {
		succeeds("$path:help")
		return ProjectModel.read(file("${path.removePrefix(":").replace(':', '/')}/build/xdl-test-model.txt"))
	}

	fun file(relativePath: String): File =
		projectDir.resolve(relativePath).toFile().also { it.parentFile.mkdirs() }

	private fun runner(vararg arguments: String): GradleRunner {
		file("init.gradle").writeText(initScript())
		return GradleRunner.create()
			.withGradleInstallation(File(System.getProperty("junitbuild.gradle.home")))
			.withProjectDir(projectDir.toFile())
			// Without an access key, the test builds publish no Build Scan.
			.withEnvironment(System.getenv().filterKeys { !it.startsWith("DEVELOCITY") && !it.startsWith("GRADLE_ENTERPRISE") })
			// The test builds use no remote build cache.
			.withArguments(listOf("--init-script", "init.gradle", "--no-build-cache", "--stacktrace") + arguments)
			.forwardOutput()
	}

	/** The settings of this repository, with the included builds by absolute path, and [projects]. */
	private fun settings(projects: List<String>): String {
		val settings = repositoryDir.resolve("settings.gradle.xdl").readText()
		val includedBuilds = Regex("""includedBuilds \[[^]]*]""")
		val projectLayout = Regex("""\n\s*\{ id "junitbuild.project-layout" }""")
		val rootProject = Regex("""rootProject \{[^}]*}""")
		check(includedBuilds.containsMatchIn(settings) && projectLayout.containsMatchIn(settings) && rootProject.containsMatchIn(settings)) {
			"The settings of the repository changed; update ${AbstractDeclarativeTest::class.simpleName}."
		}
		val includes = (listOf(":junit-bom") + STUB_PROJECTS + projects).joinToString(", ") { "\"${it.removePrefix(":")}\"" }
		return settings
			.replace(includedBuilds, """includedBuilds ["${repositoryDir.resolve("gradle/base")}", "${repositoryDir.resolve("gradle/plugins")}"]""")
			.replace(projectLayout, "")
			.replace(rootProject, """rootProject { name "test-build" }
			  |  include [$includes]""".trimMargin())
	}

	private fun initScript(): String {
		val mavenizedPaths = mavenized.sorted().joinToString(", ") { "'$it'" }
		val modularPaths = modular.sorted().joinToString(", ") { "'$it'" }
		return """
			beforeSettings { settings ->
			    settings.enableFeaturePreview('STABLE_CONFIGURATION_CACHE')
			    settings.enableFeaturePreview('TYPESAFE_PROJECT_ACCESSORS')
			    settings.enableFeaturePreview('NO_IMPLICIT_LOOKUP_IN_PARENT_PROJECTS')
			    settings.enableFeaturePreview('ENHANCED_GRAPH_ORDERING')
			    settings.gradle.lifecycle.beforeProject { project ->
			        project.extensions.extraProperties.set('mavenizedProjectPaths', [$mavenizedPaths])
			        project.extensions.extraProperties.set('modularProjectPaths', [$modularPaths])
			    }
			    settings.gradle.lifecycle.afterProject { project ->
			        def lines = []
			        project.tasks.names.each { lines << "task " + it }
			        project.tasks.withType(Test).each { test ->
			            lines << "testFilter " + test.name + " " + test.filter.includePatterns.sort().join(",")
			            if (test.options instanceof org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions) {
			                lines << "testTags " + test.name + " " + test.options.includeTags.sort().join(",")
			            }
			        }
			        project.configurations.each { configuration ->
			            configuration.dependencies.each { d ->
			                def text = d instanceof ProjectDependency ? 'project ' + d.path : d.group + ':' + d.name
			                if (d instanceof ModuleDependency) {
			                    def category = d.attributes.keySet().find { it.name == 'org.gradle.category' }
			                    if (category) text += ' category=' + d.attributes.getAttribute(category)
			                    d.requestedCapabilities.each { text += ' capability=' + it.group + ':' + it.name }
			                    d.excludeRules.each { text += ' exclude=' + it.group }
			                }
			                if (d.reason) text += ' because=' + d.reason
			                lines << "dependency " + configuration.name + " " + text
			            }
			        }
			        project.tasks.withType(JavaCompile).each { compile ->
			            lines << "compilerArgs " + compile.name + " " + compile.options.compilerArgs.join(" ")
			        }
			        project.tasks.withType(Jar).matching { it.name == 'jar' }.each { jar ->
			            jar.manifest.attributes.each { key, value -> lines << "manifest " + key + "=" + value }
			        }
			        ['jar', 'shadowJar'].each { name ->
			            def task = project.tasks.findByName(name)
			            def bundle = task?.extensions?.findByName('bundle')
			            if (bundle) lines << "bnd " + name + " " + bundle.bnd.get().replace('\n', '\\n')
			        }
			        def file = project.layout.buildDirectory.file('xdl-test-model.txt').get().asFile
			        file.parentFile.mkdirs()
			        file.text = lines.join('\n')
			    }
			}
		""".trimIndent()
	}

	companion object {
		val repositoryDir = File(System.getProperty("junitbuild.repository.dir"))

		/** Empty libraries that stand in for the projects that the test conventions depend on. */
		val STUB_PROJECTS = listOf(":junit-jupiter", ":junit-platform-launcher", ":junit-platform-reporting")
	}
}

/** What the init script of the test build recorded about a project after its evaluation. */
class ProjectModel(private val lines: List<String>) {

	/** The names of the tasks of the project. */
	val tasks: List<String> = lines.filter { it.startsWith("task ") }.map { it.removePrefix("task ") }

	/** The declared dependencies of [configuration], in order, modules without their version. */
	fun dependencies(configuration: String): List<String> =
		lines.filter { it.startsWith("dependency $configuration ") }.map { it.removePrefix("dependency $configuration ") }

	/** The patterns of the test names that the Test task [task] runs. Empty for all tests. */
	fun testFilter(task: String): List<String> = valuesOf("testFilter $task")

	/** The tags of the tests that the Test task [task] runs. Empty for all tests. */
	fun includeTags(task: String): List<String> = valuesOf("testTags $task")

	private fun valuesOf(prefix: String): List<String> =
		lines.single { it == prefix || it.startsWith("$prefix ") }.removePrefix(prefix).trim().split(",").filter { it.isNotEmpty() }

	/** The options of the Java compile task [task]. */
	fun compilerArgs(task: String): List<String> =
		lines.single { it == "compilerArgs $task" || it.startsWith("compilerArgs $task ") }.removePrefix("compilerArgs $task").trim().split(" ").filter { it.isNotEmpty() }

	/** The value of the attribute [name] of the manifest of the jar, or null when it has none. */
	fun manifestAttribute(name: String): String? =
		lines.firstOrNull { it.startsWith("manifest $name=") }?.removePrefix("manifest $name=")

	/** The bnd instructions of the task [task], or null when it has none. */
	fun bnd(task: String = "jar"): String? =
		lines.firstOrNull { it.startsWith("bnd $task ") }?.removePrefix("bnd $task ")?.replace("\\n", "\n")

	companion object {
		fun read(file: File) = ProjectModel(file.readLines())
	}
}
