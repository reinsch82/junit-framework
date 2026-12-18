package junitbuild.xdl

import junitbuild.extensions.javaModuleName
import junitbuild.generator.GenerateJreRelatedSourceCode
import org.gradle.api.Project
import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.xdl.Reaction
import org.gradle.api.xdl.ReactionScope
import org.gradle.plugins.ide.eclipse.model.EclipseModel
import org.gradle.kotlin.dsl.get
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.testing.base.TestingExtension

// --- Roots -------------------------------------------------------------------------------------

class JunitBuildReaction : Reaction<JunitBuild, Project> {
	override fun on(data: JunitBuild, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.build-root")
		context.description = data.description().get()
		context.group = data.group().get()
		data.coverage().orNull?.forEach { path ->
			context.dependencies.add("jacocoAggregation", context.dependencies.project(mapOf("path" to path)))
		}
	}
}

class JunitBomReaction : Reaction<JunitBom, Project> {
	override fun on(data: JunitBom, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("java-platform")
		context.configurePublishing(data.pom().orNull ?: error("The BOM has no POM metadata. The plugin's defaults set it."))
		context.pluginManager.apply("junitbuild.bom")
		context.description = data.description().get()
		val pomDescription = data.pomDescription().get()
		context.the<PublishingExtension>().publications.named<MavenPublication>("maven") {
			pom.description.set(pomDescription)
		}
	}
}

class JunitLibraryReaction : Reaction<JunitLibrary, Project> {
	override fun on(data: JunitLibrary, context: Project, scope: ReactionScope) {
		context.configureLibrary(data)
	}
}

class JunitTestsReaction : Reaction<JunitTests, Project> {
	override fun on(data: JunitTests, context: Project, scope: ReactionScope) {
		context.configureKotlin()
		context.configureTesting()
		context.configureJvmProject(data)
	}
}

class JunitDocumentationReaction : Reaction<JunitDocumentation, Project> {
	override fun on(data: JunitDocumentation, context: Project, scope: ReactionScope) {
		context.configureKotlin()
		context.configureTesting()
		context.configureJvmProject(data)
		context.pluginManager.apply("junitbuild.documentation")
		context.addDependencies("javadocClasspath", data.javadocClasspath())
		context.addDependencies("apiReport", data.apiReport())
		context.addDependencies("toolsImplementation", data.tools())
		context.addConstraints("plantuml", data.plantumlConstraints())
	}
}

// --- Features that a project turns on with a block -----------------------------------------------

class KotlinLanguageReaction : Reaction<KotlinLanguage, Project> {
	override fun on(data: KotlinLanguage, context: Project, scope: ReactionScope) {
		context.configureKotlin()
	}
}

class TestFixturesReaction : Reaction<TestFixtures, Project> {
	override fun on(data: TestFixtures, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("java-test-fixtures")
	}
}

class TestConventionsReaction : Reaction<TestConventions, Project> {
	override fun on(data: TestConventions, context: Project, scope: ReactionScope) {
		context.configureTesting()
	}
}

class GroovyLanguageReaction : Reaction<GroovyLanguage, Project> {
	override fun on(data: GroovyLanguage, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("groovy")
		// Developers need no Groovy plugin for Eclipse to work with the code base.
		context.the<EclipseModel>().project {
			natures.removeAll { it == "org.eclipse.jdt.groovy.core.groovyNature" }
		}
	}
}

class Junit4CompatibilityReaction : Reaction<Junit4Compatibility, Project> {
	override fun on(data: Junit4Compatibility, context: Project, scope: ReactionScope) {
		context.configureJunit4Compatibility(data)
	}
}

class CodeGeneratorReaction : Reaction<CodeGenerator, Project> {
	override fun on(data: CodeGenerator, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.code-generator")
	}
}

// --- One-off logic ------------------------------------------------------------------------------

class JreTestDoublesReaction : Reaction<JreTestDoubles, Project> {
	override fun on(data: JreTestDoubles, context: Project, scope: ReactionScope) = with(context) {
		val maxVersion = data.maxVersion().get()
		val generateJreTestDouble = tasks.register<GenerateJreRelatedSourceCode>("generateJreTestDouble") {
			templateDir.set(layout.projectDirectory.dir("src/templates/resources/main"))
			targetDir.set(layout.buildDirectory.dir("generated/sources/jte/testDouble"))
			this.maxVersion.set(maxVersion)
			fileNamePrefix.set("TestDouble")
			additionalTemplateParameters.set(mapOf("classNamePrefix" to "TestDouble"))
		}
		// The `testFixtures {}` block of the project applies the plugin, maybe after this reaction.
		pluginManager.withPlugin("java-test-fixtures") {
			the<SourceSetContainer>()["testFixtures"].java.srcDir(generateJreTestDouble.map { it.targetDir })
		}
	}
}

class PatchModuleReaction : Reaction<PatchModule, Project> {
	override fun on(data: PatchModule, context: Project, scope: ReactionScope) = with(context) {
		val moduleName = javaModuleName
		val mainOutput = files(the<SourceSetContainer>()["main"].output)
		tasks.named<JavaCompile>("compileJava") {
			options.compilerArgumentProviders.add(CommandLineArgumentProvider {
				listOf("--patch-module", "$moduleName=${mainOutput.asPath}")
			})
		}
		Unit
	}
}

class VintageEngineReaction : Reaction<VintageEngine, Project> {
	override fun on(data: VintageEngine, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.vintage-engine")
	}
}

class StandaloneConsoleLauncherReaction : Reaction<StandaloneConsoleLauncher, Project> {
	override fun on(data: StandaloneConsoleLauncher, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.standalone-console-launcher")
	}
}

class JupiterTestsReaction : Reaction<JupiterTests, Project> {
	override fun on(data: JupiterTests, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.jupiter-tests")
	}
}

class PlatformTestsReaction : Reaction<PlatformTests, Project> {
	override fun on(data: PlatformTests, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.platform-tests")
		context.addDependencies("processStarterImplementation", data.processStarter())
		context.addDependencies("woodstox", data.woodstox())
	}
}

class ToolingSupportTestsReaction : Reaction<ToolingSupportTests, Project> {
	override fun on(data: ToolingSupportTests, context: Project, scope: ReactionScope) {
		context.pluginManager.apply("junitbuild.tooling-support-tests")
		context.addDependencies("thirdPartyJars", data.thirdPartyJars())
		context.addConstraints("thirdPartyJars", data.thirdPartyJarsConstraints())
		context.addDependencies("antJars", data.antJars())
		val suites = context.the<TestingExtension>().suites
		mapOf("archUnit" to data.archUnit(), "graalVmTest" to data.graalVmTest()).forEach { (name, suiteData) ->
			val dependencies = suiteData.orNull ?: return@forEach
			suites.named<JvmTestSuite>(name) {
				dependencies.implementation().orNull?.forEach { this.dependencies.implementation.add(context, it) }
				dependencies.runtimeOnly().orNull?.forEach { this.dependencies.runtimeOnly.add(context, it) }
			}
		}
	}
}
