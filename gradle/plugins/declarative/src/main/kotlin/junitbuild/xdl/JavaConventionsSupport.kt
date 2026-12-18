package junitbuild.xdl

import JavaLibraryExtension
import buildparameters.BuildParametersExtension
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import junitbuild.metadata.buildMetadata
import org.gradle.api.Project
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.GroovyCompile
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType

/**
 * The conventions of every Java project of the build: reproducible archives, the manifest of the
 * jar, strict compiler warnings, the Java versions of the main code and of the tests, Checkstyle,
 * Error Prone, JaCoCo and Eclipse. The extension `javaLibrary` holds the Java versions.
 */
internal fun Project.applyJavaConventions() {
	pluginManager.apply("java-library")
	pluginManager.apply("junitbuild.base-conventions")
	pluginManager.apply("junitbuild.build-parameters")
	pluginManager.apply("junitbuild.checkstyle-conventions")
	pluginManager.apply("junitbuild.eclipse-conventions")
	pluginManager.apply("junitbuild.jacoco-java-conventions")
	pluginManager.apply("junitbuild.java-errorprone-conventions")
	val buildParameters = the<BuildParametersExtension>()

	val buildMetadata = project.buildMetadata

	val extension = extensions.create<JavaLibraryExtension>("javaLibrary")

	the<JavaPluginExtension>().modularity.inferModulePath.set(true)

	tasks.withType<AbstractArchiveTask>().configureEach {
		reproducibleFileTimestamp.set(buildMetadata.map { it.buildTimestamp.toEpochMilli() })
		isReproducibleFileOrder = true
		dirPermissions {
			unix("rwxr-xr-x")
		}
		filePermissions {
			unix("rw-r--r--")
		}
	}

	normalization {
		runtimeClasspath {
			metaInf {
				// Ignore inconsequential JAR manifest attributes such as timestamps and the commit checksum.
				// This is used when checking whether runtime classpaths, e.g. of test tasks, have changed and
				// improves cacheability of such tasks.
				ignoreAttribute("Built-By")
				ignoreAttribute("Build-Date")
				ignoreAttribute("Build-Time")
				ignoreAttribute("Build-Revision")
				ignoreAttribute("Created-By")
			}
		}
	}

	tasks.named<Jar>("jar") {
		manifest {
			attributes(
				mapOf(
					"Created-By" to (buildParameters.manifest.createdBy.orNull
						?: "${System.getProperty("java.version")} (${System.getProperty("java.vendor")} ${System.getProperty("java.vm.version")})"),
					"Built-By" to buildParameters.manifest.builtBy.orElse("JUnit Team"),
					"Build-Date" to buildMetadata.map { it.buildDate },
					"Build-Time" to buildMetadata.map { it.buildTime },
					"Build-Revision" to buildMetadata.map { it.buildRevision },
					"Specification-Title" to project.name,
					"Specification-Version" to (project.version as String).substringBefore('-'),
					"Specification-Vendor" to "junit.org",
					"Implementation-Title" to project.name,
					"Implementation-Version" to project.version,
					"Implementation-Vendor" to "junit.org",
				)
			)
		}
	}

	tasks.withType<ShadowJar>().configureEach {
		outputs.doNotCacheIf("Shadow jar contains a Manifest with Build-Time") { true }
	}

	tasks.withType<JavaCompile>().configureEach {
		options.encoding = "UTF-8"
		options.compilerArgs.addAll(listOf(
			"-Xlint:all", // Enables all recommended warnings.
			"-Werror", // Terminates compilation when warnings occur.
			"-parameters", // Generates metadata for reflection on method parameters.
		))
	}

	tasks.named<JavaCompile>("compileJava") {
		options.compilerArgs.addAll(listOf(
			"--module-version", "${project.version}"
		))
	}

	listOf("apiElements", "runtimeElements").forEach {
		configurations.named(it) {
			attributes {
				attributeProvider(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, extension.mainJavaVersion.map { it.majorVersion.toInt() })
			}
		}
	}

	tasks.named<JavaCompile>("compileJava") {
		options.release.set(extension.mainJavaVersion.map { it.majorVersion.toInt() })
	}
	tasks.named<JavaCompile>("compileTestJava") {
		options.release.set(extension.testJavaVersion.map { it.majorVersion.toInt() })
	}

	afterEvaluate {
		pluginManager.withPlugin("groovy") {
			tasks.named<GroovyCompile>("compileGroovy").configure {
				// Groovy compiler does not support the --release flag.
				sourceCompatibility = extension.mainJavaVersion.get().majorVersion
				targetCompatibility = extension.mainJavaVersion.get().majorVersion
			}
			tasks.withType<GroovyCompile>().named { it.startsWith("compileTest") }.configureEach {
				// Groovy compiler does not support the --release flag.
				sourceCompatibility = extension.testJavaVersion.get().majorVersion
				targetCompatibility = extension.testJavaVersion.get().majorVersion
			}
		}
	}

	val checkstyleConfigDirectory = the<CheckstyleExtension>().configDirectory
	val mainRules = resources.text.fromFile(checkstyleConfigDirectory.file("checkstyleMain.xml"))
	val testRules = resources.text.fromFile(checkstyleConfigDirectory.file("checkstyleTest.xml"))
	tasks.named<Checkstyle>("checkstyleMain") {
		config = mainRules
	}
	tasks.named<Checkstyle>("checkstyleTest") {
		config = testRules
	}

	pluginManager.withPlugin("java-test-fixtures") {
		tasks.named<Checkstyle>("checkstyleTestFixtures") {
			config = testRules
		}
		tasks.named<JavaCompile>("compileTestFixturesJava") {
			options.release.set(extension.testJavaVersion.map { it.majorVersion.toInt() })
		}
	}
}
