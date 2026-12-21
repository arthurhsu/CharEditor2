import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    base
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.androidx.room) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}

val ktlint = configurations.dependencyScope("ktlint")
val ktlintClasspath =
    configurations.resolvable("ktlintClasspath") {
        extendsFrom(ktlint.get())
    }

dependencies {
    ktlint(libs.ktlint.cli) {
        attributes {
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        }
    }
}

val ktlintPatterns =
    listOf(
        "*.kts",
        "app/*.kts",
        "app/src/**/*.kt",
    )

val ktlintInputFiles =
    layout.projectDirectory.asFileTree.matching {
        include(".editorconfig", "*.kts", "app/*.kts", "app/src/**/*.kt")
    }

val ktlintReportFile = layout.buildDirectory.file("reports/ktlint/ktlint.txt")

val ktlintCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Check Kotlin code style and 135-char line width via ktlint."
    classpath = ktlintClasspath.get()
    mainClass.set("com.pinterest.ktlint.Main")
    inputs.files(ktlintInputFiles).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(ktlintReportFile)
    args(
        listOf(
            "--editorconfig=.editorconfig",
            "--reporter=plain,output=${ktlintReportFile.get().asFile.relativeTo(projectDir).path}",
        ) + ktlintPatterns,
    )
}

val ktlintFormat by tasks.registering(JavaExec::class) {
    group = "formatting"
    description = "Format Kotlin sources using ktlint."
    classpath = ktlintClasspath.get()
    mainClass.set("com.pinterest.ktlint.Main")
    args(listOf("-F", "--editorconfig=.editorconfig") + ktlintPatterns)
}

@CacheableTask
abstract class CheckMarkdownLineLengthTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val markdownFiles: ConfigurableFileCollection

    @get:Input
    abstract val maxLineLength: Property<Int>

    @get:Internal
    abstract val rootDirPath: Property<String>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val limit = maxLineLength.get()
        val rootPath = java.io.File(rootDirPath.get()).toPath()
        val violations = mutableListOf<String>()
        for (file in markdownFiles.files.sorted()) {
            val relPath = rootPath.relativize(file.toPath()).toString()
            file.useLines { lines ->
                lines.forEachIndexed { idx, line ->
                    if (line.length > limit) {
                        violations += "$relPath:${idx + 1} (${line.length} > $limit)"
                    }
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Markdown lines exceed $limit chars:\n" + violations.joinToString("\n"),
            )
        }
        val out = reportFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText("OK\n")
    }
}

val checkMarkdownLineLength by tasks.registering(CheckMarkdownLineLengthTask::class) {
    group = "verification"
    description = "Verify project markdown docs stay within 135 chars per line."
    maxLineLength.set(135)
    rootDirPath.set(layout.projectDirectory.asFile.absolutePath)
    reportFile.set(layout.buildDirectory.file("reports/docs/markdown-line-length.txt"))
    markdownFiles.from(
        layout.projectDirectory.asFileTree.matching {
            include("artifacts/IMPLEMENTATION_PLAN.md", "README.md", "docs/**/*.md")
            exclude("**/build/**", ".gradle/**", ".idea/**")
        },
    )
}

val checkStyle by tasks.registering {
    group = "verification"
    description = "Run ktlintCheck and markdown line-length verification."
    dependsOn(ktlintCheck, checkMarkdownLineLength)
}

tasks.named("check") {
    dependsOn(checkStyle)
}
