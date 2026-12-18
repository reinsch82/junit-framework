package junitbuild.xdl

import License
import buildparameters.BuildParametersExtension
import junitbuild.extensions.artifactGroup
import junitbuild.extensions.isSnapshot
import junitbuild.publishing.TEMP_MAVEN_REPO_ATTRIBUTE
import junitbuild.publishing.TEMP_MAVEN_REPO_ATTRIBUTE_VALUE
import junitbuild.release.VerifyBinaryArtifactsAreIdentical
import org.gradle.api.Project
import org.gradle.api.attributes.Category
import org.gradle.api.component.AdhocComponentWithVariants
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType
import org.gradle.plugins.signing.Sign
import org.gradle.plugins.signing.SigningExtension

// Publishing to Maven Central, for the published libraries and the BOM.

/**
 * Publishes the project as the Maven publication `maven`, with the POM metadata [pom], signed for
 * releases. The task `publishAllPublicationsToTempRepository` publishes it to
 * `build/temp-maven-repo`, which other projects consume through `tempMavenRepoElements`.
 */
internal fun Project.configurePublishing(pom: Pom) {
	pluginManager.apply("maven-publish")
	pluginManager.apply("signing")
	pluginManager.apply("junitbuild.base-conventions")
	pluginManager.apply("junitbuild.build-parameters")
	pluginManager.apply("junitbuild.license")
	val buildParameters = the<BuildParametersExtension>()

	group = buildParameters.publishing.group.getOrElse(artifactGroup)

	val tempMavenRepoDir = layout.buildDirectory.dir("temp-maven-repo")

	val clearTempMavenRepo = tasks.register<Delete>("clearTempMavenRepo") {
		delete(tempMavenRepoDir)
	}

	tasks.withType<PublishToMavenRepository>().named { it.endsWith("ToTempRepository") }.configureEach {
		dependsOn(clearTempMavenRepo)
	}

	configurations.consumable("tempMavenRepoElements") {
		attributes {
			attribute(TEMP_MAVEN_REPO_ATTRIBUTE, TEMP_MAVEN_REPO_ATTRIBUTE_VALUE)
			attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, TEMP_MAVEN_REPO_ATTRIBUTE_VALUE))
		}
		outgoing.artifact(tempMavenRepoDir) {
			builtBy("publishAllPublicationsToTempRepository")
		}
	}

	// Verify that this project's freshly built artifacts are byte-for-byte identical
	// to the ones already staged in the remote repository. Gated on the `java`
	// plugin since jar-less projects (e.g. the BOM) publish no artifacts to compare.
	pluginManager.withPlugin("java") {
		tasks.register<VerifyBinaryArtifactsAreIdentical>("verifyArtifactsInStagingRepositoryAreReproducible") {
			dependsOn("publishAllPublicationsToTempRepository")
			localRepoDir.set(tempMavenRepoDir)
		}
	}

	val signArtifacts = buildParameters.publishing.signArtifacts.getOrElse(!(project.version.isSnapshot() || buildParameters.ci))
	val publishing = the<PublishingExtension>()

	the<SigningExtension>().apply {
		useGpgCmd()
		sign(publishing.publications)
		isRequired = signArtifacts
	}

	tasks.withType<Sign>().configureEach {
		enabled = signArtifacts
	}

	val license = the<License>()
	val projectUrl = pom.url().get()
	val scm = pom.scm()
	val scmConnection = scm.connection().get()
	val scmDeveloperConnection = scm.developerConnection().get()
	val scmUrl = scm.url().get()
	val developers = pom.developers().get().map { Triple(it.id().get(), it.name().get(), it.email().get()) }
	publishing.apply {
		repositories {
			maven {
				name = "temp"
				url = uri(tempMavenRepoDir)
			}
		}
		publications {
			create<MavenPublication>("maven") {
				version = buildParameters.jitpack.version
					.map { value ->
						val pattern = "(.+)-[0-9a-f]+-\\d+".toRegex()
						val matcher = requireNotNull(pattern.matchEntire(value)) {
							"Jitpack version does not match expected pattern: $pattern"
						}
						matcher.groupValues[1] + "-SNAPSHOT"
					}
					.getOrElse(project.version.toString())
				pom {
					name.set(provider {
						project.description ?: "${project.group}:${project.name}"
					})
					url.set(projectUrl)
					scm {
						connection.set(scmConnection)
						developerConnection.set(scmDeveloperConnection)
						url.set(scmUrl)
					}
					licenses {
						license {
							name.set(license.name)
							url.set(license.url.toString())
						}
					}
					developers {
						developers.forEach { (developerId, developerName, developerEmail) ->
							developer {
								id.set(developerId)
								name.set(developerName)
								email.set(developerEmail)
							}
						}
					}
				}
			}
		}
	}
}

/**
 * Publishes a library: its Javadoc and sources jars, its OSGi metadata, and its binary
 * compatibility with the previous release. [publishedJar] names the jar task of the library.
 */
internal fun Project.configurePublishedLibrary(data: JunitLibrary, publishedJar: String) {
	val buildParameters = the<BuildParametersExtension>()

	pluginManager.apply("junitbuild.javadoc-conventions")
	configurePublishing(data.pom().orNull ?: error("Project '$path' has no POM metadata. The plugin's defaults set it."))
	configureOsgi(data.osgi().get(), publishedJar)
	pluginManager.apply("junitbuild.backward-compatibility")

	the<JavaPluginExtension>().withSourcesJar()

	tasks.named<Jar>("sourcesJar").configure {
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	pluginManager.withPlugin("java-test-fixtures") {
		val javaComponent = components.getByName("java") as AdhocComponentWithVariants
		javaComponent.withVariantsFromConfiguration(configurations.getByName("testFixturesApiElements")) { skip() }
		javaComponent.withVariantsFromConfiguration(configurations.getByName("testFixturesRuntimeElements")) { skip() }
	}

	val javaComponent = components.getByName("java")
	val useVersionMapping = !buildParameters.jitpack.version.isPresent
	the<PublishingExtension>().publications.named<MavenPublication>("maven") {
		from(javaComponent)
		if (useVersionMapping) {
			versionMapping {
				allVariants {
					fromResolutionResult()
				}
			}
		}
		pom {
			description.set(provider { "Module \"${project.name}\" of JUnit" })
		}
	}

	if (!project.version.isSnapshot()) {
		listOf("compileClasspath", "runtimeClasspath").forEach {
			configurations.named(it) {
				resolutionStrategy.failOnChangingVersions()
			}
		}
	}
}
