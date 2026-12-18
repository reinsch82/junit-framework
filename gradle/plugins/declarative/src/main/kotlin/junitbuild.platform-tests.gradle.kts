// Build logic of the platform tests, moved from their build script.
import junitbuild.extensions.capitalized
import junitbuild.extensions.mavenizedProjects
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import com.gradle.develocity.agent.gradle.test.DevelocityTestConfiguration
import org.gradle.internal.os.OperatingSystem

plugins {
	`java-library`
	checkstyle
}

// The reaction of `junitTests` has applied the convention plugins.
val javaLibrary = the<JavaLibraryExtension>()

val sourceSet = sourceSets.create("processStarter") {
	java {
		srcDir("src/processStarter/java")
	}
}

java {
	registerFeature(sourceSet.name) {
		usingSourceSet(sourceSet)
	}
}

val woodstox = configurations.dependencyScope("woodstox")
val woodstoxRuntimeClasspath = configurations.resolvable("woodstoxRuntimeClasspath") {
	extendsFrom(configurations.testRuntimeClasspath.get())
	extendsFrom(woodstox.get())
}

dependencies {
	mavenizedProjects.filter { it.path != ":junit-platform-console-standalone" }.forEach {
		// Add all projects to the classpath for tests using classpath scanning
		testRuntimeOnly(it)
	}
}

tasks {
	withType<Test>().configureEach {
		useJUnitPlatform {
			excludeTags("exclude")
		}
		jvmArgs("-Xmx1g")
		the<DevelocityTestConfiguration>().apply {
			testDistribution {
				// Retry in a new JVM on Windows to improve chances of successful retries when
				// cached resources are used (e.g. in ClasspathScannerTests)
				retryInSameJvm = !OperatingSystem.current().isWindows
			}
		}
	}
	test {
		// Additional inputs for remote execution with Test Distribution
		inputs.dir("src/test/resources").withPathSensitivity(RELATIVE)
	}
	val testWoodstox = register("testWoodstox", Test::class) {
		val test = testing.suites.named<JvmTestSuite>("test")
		testClassesDirs = files(test.map { it.sources.output.classesDirs })
		classpath = files(sourceSets.main.map { it.output }) + files(test.map { it.sources.output }) + woodstoxRuntimeClasspath.get()
		group = JavaBasePlugin.VERIFICATION_GROUP
		setIncludes(listOf("**/org/junit/platform/reporting/**"))
	}
	check {
		dependsOn(testWoodstox)
	}
	named<JavaCompile>(sourceSet.compileJavaTaskName).configure {
		options.release = javaLibrary.testJavaVersion.map { it.majorVersion.toInt() }
	}
	named<Checkstyle>("checkstyle${sourceSet.name.capitalized()}").configure {
		config = resources.text.fromFile(checkstyle.configDirectory.file("checkstyleMain.xml"))
	}
}
