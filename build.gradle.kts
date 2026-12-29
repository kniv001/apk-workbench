// Enforce the same policy for Android Studio and plain Gradle, without requiring Python.
val catalogs = extensions.getByType<VersionCatalogsExtension>()
val selected = catalogs.named("libs")
val floors = catalogs.named("minimum")
val requiredTools = setOf("jdk", "compileSdk", "buildTools", "gradle", "agp", "kotlin")
val optionalTools = setOf("ndk", "cmake")

fun numericVersion(tool: String, value: String): List<Int> {
    val format = when (tool) {
        "jdk", "compileSdk" -> Regex("[1-9][0-9]*")
        else -> Regex("""[1-9][0-9]*(?:\.(?:0|[1-9][0-9]*)){2}""")
    }
    require(format.matches(value)) { "Invalid stable version for $tool: $value" }
    return value.split('.').map(String::toInt)
}

require(!selected.findVersion("gradle").isPresent) { "Declare Gradle only in the Wrapper" }
val unknown = floors.versionAliases - requiredTools - optionalTools
require(unknown.isEmpty()) { "Unknown toolchain policy keys: $unknown" }
val tools = requiredTools + optionalTools.filter { selected.findVersion(it).isPresent }
for (tool in tools) {
    val floor = floors.findVersion(tool).orElseThrow {
        GradleException("Missing minimum for $tool in gradle/toolchain-policy.toml")
    }.requiredVersion
    val value = if (tool == "gradle") gradle.gradleVersion else selected.findVersion(tool)
        .orElseThrow { GradleException("Missing $tool in gradle/libs.versions.toml") }.requiredVersion

    val compared = numericVersion(tool, value).zip(numericVersion(tool, floor))
        .firstOrNull { (part, min) -> part != min }
    require(compared == null || compared.first > compared.second) {
        "$tool $value is below the supported minimum $floor"
    }
}

val requiredJdk = libs.versions.jdk.get().toInt()
val runningJdk = JavaVersion.current().majorVersion.toInt()
require(runningJdk >= requiredJdk) {
    "Gradle runs on JDK $runningJdk, but this project requires JDK $requiredJdk or later. " +
        "Check JAVA_HOME or the IDE Gradle JDK."
}
logger.lifecycle("Build environment: Gradle ${gradle.gradleVersion}, JDK $runningJdk (requested $requiredJdk)")
