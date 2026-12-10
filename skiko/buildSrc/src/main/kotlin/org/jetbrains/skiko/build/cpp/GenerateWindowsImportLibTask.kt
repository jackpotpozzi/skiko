package org.jetbrains.skiko.build.cpp

import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.jetbrains.skiko.build.utils.Arch

/**
 * Extracts exported C symbols from a Windows DLL via `dumpbin /EXPORTS`, writes a `.def` file,
 * and builds a MinGW-compatible `.dll.a` import library using `llvm-dlltool`.
 */
abstract class GenerateWindowsImportLibTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:InputFile
    abstract val dllFile: RegularFileProperty

    @get:Input
    abstract val dumpbinExecutable: Property<String>

    @get:Input
    abstract val dlltoolExecutable: Property<String>

    @get:Input
    abstract val targetArch: Property<Arch>

    @get:OutputFile
    abstract val defFile: RegularFileProperty

    @get:OutputFile
    abstract val importLibFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val dll = dllFile.get().asFile
        require(dll.isFile) { "DLL file does not exist: ${dll.absolutePath}" }

        val stdout = ByteArrayOutputStream()
        execOperations.exec {
            commandLine(dumpbinExecutable.get(), "/NOLOGO", "/EXPORTS", dll.absolutePath)
            standardOutput = stdout
        }

        val exports = parseDumpbinExports(stdout.toString(Charsets.UTF_8))
        require(exports.isNotEmpty()) {
            "No exported symbols found in ${dll.absolutePath}"
        }

        val def = defFile.get().asFile
        def.parentFile.mkdirs()
        def.writeText(buildString {
            appendLine("LIBRARY ${dll.name}")
            appendLine("EXPORTS")
            exports.forEach { appendLine(it) }
        })

        val importLib = importLibFile.get().asFile
        importLib.parentFile.mkdirs()
        if (importLib.exists()) {
            importLib.delete()
        }

        val machine = when (targetArch.get()) {
            Arch.X64 -> "i386:x86-64"
            Arch.Arm64 -> "arm64"
            else -> error("Unsupported Windows architecture: ${targetArch.get()}")
        }

        execOperations.exec {
            commandLine(
                dlltoolExecutable.get(),
                "-m", machine,
                "-d", def.absolutePath,
                "-l", importLib.absolutePath,
                "-D", dll.name,
            )
        }

        require(importLib.isFile && importLib.length() > 0L) {
            "Failed to generate import library: ${importLib.absolutePath}"
        }
        logger.lifecycle("Generated ${importLib.name} with ${exports.size} exports from ${dll.name}")
    }

    private fun parseDumpbinExports(output: String): List<String> {
        val whitespace = Regex("\\s+")
        val symbols = LinkedHashSet<String>()
        var inExportsTable = false
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (!inExportsTable) {
                if (line.startsWith("ordinal") && line.contains("name")) {
                    inExportsTable = true
                }
                continue
            }
            if (line.startsWith("Summary")) {
                break
            }
            if (line.isEmpty()) continue
            val tokens = line.split(whitespace)
            if (tokens.size >= 4 && tokens[0].toIntOrNull() != null) {
                val symbol = tokens[3]
                if (symbol.isNotEmpty() && symbol != "[NONAME]") {
                    symbols.add(symbol)
                }
            }
        }
        return symbols.toList()
    }
}
