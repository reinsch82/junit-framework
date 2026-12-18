// Build logic of the Jupiter tests, moved from their build script.
import org.gradle.api.tasks.PathSensitivity.RELATIVE

plugins {
	`java-library`
}

tasks {
	test {
		inputs.dir("src/test/resources").withPathSensitivity(RELATIVE)
		systemProperty("developmentVersion", version)
	}
}
