package junitbuild.xdl

import JavaLibraryExtension
import junitbuild.extensions.dependencyFromLibs
import junitbuild.extensions.requiredVersionFromLibs
import me.champeau.jmh.JmhParameters
import net.ltgt.gradle.errorprone.errorprone
import net.ltgt.gradle.nullaway.nullaway
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.kotlin.dsl.get
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType
import org.gradle.testing.base.TestingExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// The build logic of the blocks `kotlin {}`, `junit4Compatibility {}` and `jmh {}`.

/** Compiles Kotlin, for the block `kotlin {}` and for the roots whose projects always hold Kotlin code. */
internal fun Project.configureKotlin() {
	// A library has applied the conventions in its root's reaction already.
	if (!pluginManager.hasPlugin("junitbuild.java-library-conventions")) {
		pluginManager.apply("junitbuild.java-library-conventions")
		addLicenseFiles()
	}
	pluginManager.apply("org.jetbrains.kotlin.jvm")

	tasks.named("kotlinSourcesJar") {
		enabled = false
	}

	val javaLibrary = the<JavaLibraryExtension>()
	tasks.withType<KotlinCompile>().configureEach {
		compilerOptions {
			jvmTarget.set(javaLibrary.mainJavaVersion.map { JvmTarget.fromTarget(it.toString()) })

			apiVersion.set(KotlinVersion.KOTLIN_2_1) // remove suppression below when upgrading
			languageVersion.set(apiVersion)

			allWarningsAsErrors.convention(true)
			javaParameters.set(true)

			freeCompilerArgs.add("-opt-in=kotlin.RequiresOptIn")
			freeCompilerArgs.add(jvmTarget.map { "-Xjdk-release=${JavaVersion.toVersion(it.target).majorVersion}" })
			// Silence deprecation warning for language/API version which is fixed to 2.1 for backward compatibility
			freeCompilerArgs.add("-Xsuppress-version-warnings")
		}
	}
	tasks.named<KotlinCompile>("compileTestKotlin") {
		compilerOptions.jvmTarget.set(javaLibrary.testJavaVersion.map { JvmTarget.fromTarget(it.toString()) })
	}

	configurations.named { it == "kotlinBouncyCastleConfiguration" }.configureEach {
		resolutionStrategy {
			eachDependency {
				if (requested.group == "org.bouncycastle") {
					useVersion("1.85")
					because("Workaround for CVE-2026-8763 et al (used by kotlin plugin)")
				}
			}
		}
	}
}

/** Adds the task `test_4_12`, which runs the tests against JUnit 4.12, and which `check` depends on. */
internal fun Project.configureJunit4Compatibility(data: Junit4Compatibility) {
	val junit_4_12 = configurations.dependencyScope("junit_4_12")
	val junit_4_12_classpath = configurations.resolvable("junit_4_12_classpath") {
		extendsFrom(configurations["testRuntimeClasspath"])
		extendsFrom(junit_4_12.get())
	}

	dependencies.constraints.add("junit_4_12", "junit:junit") {
		version {
			strictly("4.12")
		}
	}
	// The root's reaction, which runs before this one, adds `osgiVerification` to published libraries.
	if (configurations.findByName("osgiVerification") != null) {
		dependencies.add("osgiVerification", dependencyFromLibs("junit4-bundle"))
	}

	val testSuite = the<TestingExtension>().suites.named<JvmTestSuite>("test")
	val mainSourceSet = the<SourceSetContainer>().named("main")
	val includeTestsMatching = data.includeTestsMatching().orNull
	val includeTags = data.includeTags().orNull
	val test_4_12 = tasks.register<Test>("test_4_12") {
		testClassesDirs = files(testSuite.map { it.sources.output.classesDirs })
		classpath = files(mainSourceSet.map { it.output }) + files(testSuite.map { it.sources.output }) + junit_4_12_classpath.get()
		includeTestsMatching?.let { patterns -> filter { patterns.forEach(::includeTestsMatching) } }
		includeTags?.let { tags -> (options as JUnitPlatformOptions).includeTags(*tags.toTypedArray()) }
	}
	tasks.named("check") {
		dependsOn(test_4_12)
	}
}

/** Adds the benchmarks of the block `jmh {}`. */
internal fun Project.configureJmh(data: Jmh) {
	pluginManager.apply("me.champeau.jmh")
	the<JmhParameters>().apply {
		jmhVersion.set(requiredVersionFromLibs("jmh"))
		data.duplicateClasses().orNull?.let { duplicateClassesStrategy.set(org.gradle.api.file.DuplicatesStrategy.valueOf(it.toString().uppercase())) }
		data.fork().orNull?.let { fork.set(it) }
		data.warmupIterations().orNull?.let { warmupIterations.set(it) }
		data.iterations().orNull?.let { iterations.set(it) }
	}
	dependencies.add("jmh", dependencyFromLibs("jmh-core"))
	dependencies.add("jmhAnnotationProcessor", dependencyFromLibs("jmh-generator-annprocess"))
	pluginManager.withPlugin("checkstyle") {
		// use same style rules as defined for tests
		val testRules = resources.text.fromFile(the<CheckstyleExtension>().configDirectory.file("checkstyleTest.xml"))
		tasks.named<Checkstyle>("checkstyleJmh").configure {
			config = testRules
		}
	}
	val args = data.compilerArgs().orNull
	val initializers = data.nullawayInitializerAnnotations().orNull
	if (args != null || initializers != null) {
		tasks.named<org.gradle.api.tasks.compile.JavaCompile>("compileJmhJava") {
			args?.let { options.compilerArgs.addAll(it) }
			initializers?.let { options.errorprone.nullaway { customInitializerAnnotations.addAll(it) } }
		}
	}
}
