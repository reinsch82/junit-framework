package junitbuild.xdl

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The `junitLibrary` root: its conventions, the defaults of the plugin, and the dependency forms. */
class JunitLibraryTests : AbstractDeclarativeTest() {

	@Test
	fun `a library gets the library conventions, the BOM and the annotations`() {
		mavenized += ":lib"
		modular += ":lib"
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			  dependencies {
			    api [{ project ":other" }]
			    compileOnlyApi [{ library "opentest4j" }]
			  }
			}
			""", ":other" to """
			junitLibrary {
			  description "Other"
			}
			""")

		val lib = model(":lib")

		assertThat(lib.tasks).contains("checkstyleMain", "codeCoverageClassesJar", "publishMavenPublicationToTempRepository")
		assertThat(lib.tasks).doesNotContain("compileKotlin", "testFixturesJar", "generateOpenTestHtmlReport")
		assertThat(lib.dependencies("api")).containsExactly("project :junit-bom category=platform", "project :other")
		assertThat(lib.dependencies("compileOnlyApi"))
			.containsExactly("org.apiguardian:apiguardian-api", "org.jspecify:jspecify", "org.opentest4j:opentest4j")
	}

	@Test
	fun `a project removes the defaults that do not apply to it`() {
		mavenized += ":aggregator"
		writeBuild(":aggregator" to """
			junitLibrary {
			  description "Aggregator"
			  dependencies {
			    compileOnlyApi { remove [{ library "apiguardian" }, { library "jspecify" }] }
			    compileOnly [{ library "apiguardian" }]
			  }
			}
			""")

		val aggregator = model(":aggregator")

		assertThat(aggregator.dependencies("api")).containsExactly("project :junit-bom category=platform")
		assertThat(aggregator.dependencies("compileOnlyApi")).isEmpty()
		assertThat(aggregator.dependencies("compileOnly")).containsExactly("org.apiguardian:apiguardian-api")
	}

	@Test
	fun `each form of a dependency becomes the matching Gradle dependency`() {
		mavenized += ":fixtures"
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			  testFixtures {}
			  dependencies {
			    testImplementation [
			      "org.example:module:1.0",
			      { project ":fixtures", testFixtures true },
			      { project ":fixtures", feature "process-starter", because "it starts processes" },
			      { library "junit4", excludeGroup "org.hamcrest", because "it runs JUnit 4 tests" },
			      { library "jimfs", platform true },
			      { bundle "xmlunit" },
			    ]
			  }
			}
			""", ":fixtures" to """
			junitLibrary {
			  description "Fixtures"
			  testFixtures {}
			}
			""")

		val lib = model(":lib")

		assertThat(lib.dependencies("testImplementation")).containsSubsequence(
			"org.example:module",
			"project :fixtures capability=org.junit:fixtures-test-fixtures",
			"project :fixtures capability=org.junit:fixtures-process-starter because=it starts processes",
			"junit:junit exclude=org.hamcrest because=it runs JUnit 4 tests",
			"com.google.jimfs:jimfs category=platform",
			"org.xmlunit:xmlunit-assertj3",
			"org.xmlunit:xmlunit-placeholders",
		)
	}

	@Test
	fun `each block adds its tasks`() {
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			  kotlin {}
			  testFixtures {}
			  testing {}
			  groovy {}
			  junit4Compatibility {}
			  codeGenerator {}
			}
			""")

		assertThat(model(":lib").tasks).contains(
			"compileKotlin",
			"testFixturesJar",
			"generateOpenTestHtmlReport",
			"compileGroovy",
			"test_4_12",
			"generateCode",
		)
	}

	@Test
	fun `dependencies in a configuration that no block creates fail the build`() {
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			  dependencies {
			    testFixturesApi [{ library "opentest4j" }]
			  }
			}
			""")

		val result = fails(":lib:help")

		assertThat(result.output).contains(
			"Project ':lib' declares dependencies in 'testFixturesApi', but no plugin of the project creates that configuration.",
			"Is a block such as `testFixtures {}` missing?",
		)
	}

	@Test
	fun `the osgi block becomes bnd instructions of the jar`() {
		mavenized += ":engine"
		writeBuild(":engine" to """
			junitLibrary {
			  description "Engine"
			  osgi {
			    importPackage {
			      remove ["kotlin.*;resolution:=\"optional\""]
			      append ["org.example.*"]
			    }
			    junit4Packages ["org.junit.rules"]
			    providesEngine "example-engine"
			    requiresLauncher true
			  }
			}
			""")

		val instructions = model(":engine").bnd()!!.lines()

		assertThat(instructions.single { it.startsWith("Import-Package: ") }).isEqualTo(
			"Import-Package: org.apiguardian.*;resolution:=\"optional\",org.jspecify.*;resolution:=\"optional\"," +
				"org.junit.platform.commons.logging;status=INTERNAL,org.example.*,org.junit.rules;version=\"[4.12,5)\",*"
		)
		assertThat(instructions.single { it.startsWith("Provide-Capability: ") })
			.contains("org.junit.platform.engine;org.junit.platform.engine='example-engine'")
		assertThat(instructions.single { it.startsWith("Require-Capability: ") })
			.contains("org.junit.platform.launcher=junit-platform-launcher")
	}

	@Test
	fun `a library without an osgi block imports the default packages`() {
		mavenized += ":lib"
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			}
			""")

		val lib = model(":lib")
		val instructions = lib.bnd()!!.lines()

		assertThat(instructions).contains(
			"Import-Package: org.apiguardian.*;resolution:=\"optional\",org.jspecify.*;resolution:=\"optional\"," +
				"org.junit.platform.commons.logging;status=INTERNAL,kotlin.*;resolution:=\"optional\",*"
		)
		assertThat(lib.tasks).contains("verifyOSGi", "osgiProperties")
	}

	@Test
	fun `a library with a shadow block gets a shadow jar with its bnd instructions`() {
		mavenized += ":shaded"
		writeBuild(":shaded" to """
			junitLibrary {
			  description "Shaded"
			  shadow {}
			  osgi {
			    providesLauncher true
			  }
			}
			""")

		val shaded = model(":shaded")

		assertThat(shaded.tasks).contains("shadowJar")
		assertThat(shaded.bnd("shadowJar")).contains("org.junit.platform.launcher='junit-platform-launcher'")
	}

	@Test
	fun `a published library has the POM metadata of the build`() {
		mavenized += ":lib"
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			}
			""")

		succeeds(":lib:generatePomFileForMavenPublication")

		val pom = file("lib/build/publications/maven/pom-default.xml").readText()
		assertThat(pom)
			.contains("<name>Lib</name>")
			.contains("<description>Module \"lib\" of JUnit</description>")
			.contains("<url>https://junit.org/</url>")
			.contains("<url>https://github.com/junit-team/junit-framework</url>")
			.contains("<name>Eclipse Public License v2.0</name>")
			.contains("<id>marcphilipp</id>", "<id>mpkorstanje</id>")
	}

	@Test
	fun `disabled warnings become one -Xlint option of their compile task`() {
		mavenized += ":lib"
		writeBuild(":lib" to """
			junitLibrary {
			  description "Lib"
			  disabledWarnings [:module, :requires-automatic]
			  testDisabledWarnings [:processing]
			}
			""")

		val lib = model(":lib")

		assertThat(lib.compilerArgs("compileJava")).contains("-Xlint:-module,-requires-automatic")
		assertThat(lib.compilerArgs("compileTestJava")).contains("-Xlint:-processing")
	}

	@Test
	fun `the main class and the module name go to the manifest`() {
		mavenized += ":app"
		writeBuild(":app" to """
			junitLibrary {
			  description "App"
			  mainClass "org.example.Main"
			  automaticModuleName "org.example.app"
			}
			""")

		val app = model(":app")

		assertThat(app.manifestAttribute("Main-Class")).isEqualTo("org.example.Main")
		assertThat(app.manifestAttribute("Automatic-Module-Name")).isEqualTo("org.example.app")
	}

	@Test
	fun `the osgi block can turn off the API Guardian export and ignore export warnings`() {
		mavenized += ":aggregate"
		writeBuild(":aggregate" to """
			junitLibrary {
			  description "Aggregate"
			  osgi {
			    exportApiGuardian false
			    ignoreExportWarnings ["org.example.internal"]
			  }
			}
			""")

		val instructions = model(":aggregate").bnd()!!.lines()

		assertThat(instructions).contains(
			"-export-apiguardian:",
			"-fixupmessages.export.0: \"Export org.example.internal\";is:=ignore",
		)
	}
}
