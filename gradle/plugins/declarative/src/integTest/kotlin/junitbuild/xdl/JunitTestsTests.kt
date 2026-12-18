package junitbuild.xdl

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The `junitTests` root, for projects of tests. */
class JunitTestsTests : AbstractDeclarativeTest() {

	@Test
	fun `a project of tests compiles Kotlin, runs the test conventions, and is not published`() {
		writeBuild(":tests" to """
			junitTests {
			  junit4Compatibility {}
			  dependencies {
			    testImplementation [{ library "opentest4j" }]
			  }
			}
			""")

		val tests = model(":tests")

		assertThat(tests.tasks).contains("compileTestKotlin", "generateOpenTestHtmlReport", "test_4_12")
		assertThat(tests.tasks).doesNotContain("publishMavenPublicationToTempRepository")
		assertThat(tests.dependencies("api")).isEmpty()
		assertThat(tests.dependencies("testImplementation")).contains("org.opentest4j:opentest4j")
	}

	@Test
	fun `a project of tests offers no block for what its root always applies`() {
		writeBuild(":tests" to """
			junitTests {
			  testing {}
			}
			""")

		val result = fails(":tests:help")

		assertThat(result.output)
			.contains("unknown property 'testing'; extension 'TestConventions' is only applicable to root 'JunitLibrary'")
	}

	@Test
	fun `the junit4Compatibility block selects the tests that run against JUnit 4_12`() {
		writeBuild(":tests" to """
			junitTests {
			  junit4Compatibility {
			    includeTestsMatching ["org.example.migration.*"]
			    includeTags ["junit4"]
			  }
			}
			""", ":all" to """
			junitTests {
			  junit4Compatibility {}
			}
			""")

		val tests = model(":tests")
		assertThat(tests.testFilter("test_4_12")).containsExactly("org.example.migration.*")
		assertThat(tests.includeTags("test_4_12")).containsExactly("junit4")
		assertThat(tests.testFilter("test")).isEmpty()

		val all = model(":all")
		assertThat(all.testFilter("test_4_12")).isEmpty()
		assertThat(all.includeTags("test_4_12")).isEmpty()
	}
}
