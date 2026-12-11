package org.jetbrains.skiko.build.configuration

import java.io.File
import kotlin.collections.plus
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.getByName
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.tasks.CInteropProcess
import org.jetbrains.skiko.build.context.SkikoModuleKind
import org.jetbrains.skiko.build.context.SkikoProjectContext
import org.jetbrains.skiko.build.context.registerOrGetSkiaDirProvider
import org.jetbrains.skiko.build.cpp.CompileSkikoCppTask
import org.jetbrains.skiko.build.cpp.GenerateWindowsImportLibTask
import org.jetbrains.skiko.build.cpp.LinkSkikoTask
import org.jetbrains.skiko.build.cpp.MergeStaticArchivesTask
import org.jetbrains.skiko.build.cpp.PatchSkiaSymbolsTask
import org.jetbrains.skiko.build.cpp.WriteCInteropDefFile
import org.jetbrains.skiko.build.symbols.HideSkiaSymbolsTask
import org.jetbrains.skiko.build.dependencies.TargetEnv
import org.jetbrains.skiko.build.utils.Arch
import org.jetbrains.skiko.build.utils.OS
import org.jetbrains.skiko.build.utils.SkiaBuildType
import org.jetbrains.skiko.build.utils.compilerForTarget
import org.jetbrains.skiko.build.utils.dynamicLibExt
import org.jetbrains.skiko.build.utils.hostArch
import org.jetbrains.skiko.build.utils.isCompatibleWithHost
import org.jetbrains.skiko.build.utils.joinToTitleCamelCase
import org.jetbrains.skiko.build.utils.linkerForTarget
import org.jetbrains.skiko.build.utils.mutableListOfLinkerOptions
import org.jetbrains.skiko.build.utils.projectDirs
import org.jetbrains.skiko.build.utils.registerSkikoTask

private val nativeSymbolSourcesOsAttribute =
    Attribute.of("org.jetbrains.skiko.nativeSymbolSources.os", String::class.java)

private val nativeSymbolSourcesArchAttribute =
    Attribute.of("org.jetbrains.skiko.nativeSymbolSources.arch", String::class.java)

private val nativeSymbolSourcesUikitSimAttribute =
    Attribute.of("org.jetbrains.skiko.nativeSymbolSources.uikitSim", String::class.java)

private const val NATIVE_SYMBOL_SOURCES_USAGE = "skiko-native-symbol-sources"

fun String.withSuffix(isUikitSim: Boolean = false) =
    this + if (isUikitSim) "Sim" else ""

fun KotlinTarget.isUikitSimulator() =
    name.contains("Simulator", ignoreCase = true) || name == "tvosX64" // x64 tvOS is implicitly a simulator

fun Project.findXcodeSdkRoot(): String {
    val defaultPath = "/Applications/Xcode.app/Contents/Developer/Platforms"
    if (File(defaultPath).exists()) {
        return defaultPath.also {
            println("findXcodeSdkRoot = $it")
        }
    }

    return (project.property("skiko.ci.xcodehome") as? String)?.let {
        val sdkPath = it + "/Platforms"
        println("findXcodeSdkRoot = $sdkPath")
        sdkPath
    } ?: error("gradle property `skiko.ci.xcodehome` is not set")
}

private fun SkikoProjectContext.configureNativeSymbolSourcesElements(
    os: OS,
    arch: Arch,
    isUikitSim: Boolean,
    symbolSources: List<String>,
    builtBy: TaskProvider<*>
) = with(project) {
    configurations.create("nativeSymbolSourcesElements${joinToTitleCamelCase(os.idWithSuffix(isUikitSim), arch.id)}") {
        isCanBeConsumed = true
        isCanBeResolved = false

        attributes {
            attribute(nativeSymbolSourcesOsAttribute, os.name)
            attribute(nativeSymbolSourcesArchAttribute, arch.name)
            attribute(nativeSymbolSourcesUikitSimAttribute, isUikitSim.toString())
            attribute(
                Usage.USAGE_ATTRIBUTE,
                objects.named(Usage::class.java, NATIVE_SYMBOL_SOURCES_USAGE)
            )
        }

        symbolSources.forEach { source ->
            outgoing.artifact(file(source)) {
                this.builtBy(builtBy)
            }
        }
    }
}

fun SkikoProjectContext.nativeSymbolSourcesFor(
    os: OS,
    arch: Arch,
    isUikitSim: Boolean,
): Configuration = with(project) {
    configurations.create("nativeSymbolSources${joinToTitleCamelCase(os.idWithSuffix(isUikitSim), arch.id)}") {
        isCanBeConsumed = false
        isCanBeResolved = true

        attributes {
            attribute(nativeSymbolSourcesOsAttribute, os.name)
            attribute(nativeSymbolSourcesArchAttribute, arch.name)
            attribute(nativeSymbolSourcesUikitSimAttribute, isUikitSim.toString())
            attribute(
                Usage.USAGE_ATTRIBUTE,
                objects.named(Usage::class.java, NATIVE_SYMBOL_SOURCES_USAGE)
            )
        }
    }
}

private fun findWindowsLlvmTool(toolName: String): String {
    val pathEnv = System.getenv("PATH").orEmpty()
    for (dir in pathEnv.split(File.pathSeparator)) {
        if (dir.isBlank()) continue
        val candidate = File(dir, toolName)
        if (candidate.isFile) return candidate.absolutePath
    }
    val fallback = File("D:\\llvm_mingw\\bin", toolName)
    if (fallback.isFile) return fallback.absolutePath
    return toolName
}

private fun findKonanLinuxX64Toolchain(): Pair<File, File>? {
    val konanRoot = File(
        System.getenv("KONAN_DATA_DIR")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.konan"
    )
    val depsDir = konanRoot.resolve("dependencies")
    if (!depsDir.isDirectory) return null
    val gccDir = depsDir.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("x86_64-unknown-linux-gnu-gcc-") }
        ?.maxByOrNull { it.name }
        ?: return null
    val llvmDir = depsDir.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("llvm-") && it.resolve("bin/clang++").isFile }
        ?.maxByOrNull { it.name }
    val compilerBin = llvmDir?.resolve("bin/clang++")
        ?: gccDir.resolve("bin/x86_64-unknown-linux-gnu-g++").takeIf { it.isFile }
        ?: return null
    return compilerBin to gccDir
}

fun SkikoProjectContext.compileNativeBridgesTask(
    os: OS, arch: Arch, isUikitSim: Boolean
): TaskProvider<CompileSkikoCppTask> = with (this.project) {
    val skiaNativeDir = registerOrGetSkiaDirProvider(os, arch, isUikitSim = isUikitSim)

    val actionName = "compileNativeBridges".withSuffix(isUikitSim = isUikitSim)

    return project.registerSkikoTask<CompileSkikoCppTask>(actionName, os, arch) {
        dependsOn(skiaNativeDir)
        val unpackedSkia = skiaNativeDir.get()

        compiler.set(compilerForTarget(os, arch))
        buildTargetOS.set(os)
        if (isUikitSim) {
            buildSuffix.set("sim")
        }
        buildTargetArch.set(arch)
        buildVariant.set(buildType)

        when (os) {
            OS.IOS -> {
                val sdkRoot = findXcodeSdkRoot()
                val iphoneOsSdk = "$sdkRoot/iPhoneOS.platform/Developer/SDKs/iPhoneOS.sdk"
                val iphoneSimSdk = "$sdkRoot/iPhoneSimulator.platform/Developer/SDKs/iPhoneSimulator.sdk"
                val iosArchFlags = when (arch) {
                    Arch.Arm64 -> arrayOf(
                        "-target", if (isUikitSim) "arm64-apple-ios-simulator" else "arm64-apple-ios",
                        "-isysroot", if (isUikitSim) iphoneSimSdk else iphoneOsSdk,
                        if (isUikitSim) "-mios-simulator-version-min=12.0" else "-mios-version-min=12.0"
                    )
                    Arch.X64 -> arrayOf(
                        "-target", "x86_64-apple-ios-simulator",
                        "-mios-version-min=12.0",
                        "-isysroot", iphoneSimSdk
                    )
                    else -> throw GradleException("Unsupported arch: $arch")
                }
                flags.set(listOf(
                    *iosArchFlags,
                    *buildType.clangFlags,
                    "-stdlib=libc++",
                    *skiaPreprocessorFlags(OS.IOS, buildType),
                ))
            }
            OS.TVOS -> {
                val sdkRoot = findXcodeSdkRoot()
                val tvOsSdk = "$sdkRoot/AppleTVOS.platform/Developer/SDKs/AppleTVOS.sdk"
                val tvSimSdk = "$sdkRoot/AppleTVSimulator.platform/Developer/SDKs/AppleTVSimulator.sdk"
                val tvosArchFlags = when (arch) {
                    Arch.Arm64 -> arrayOf(
                        "-target", if (isUikitSim) "arm64-apple-tvos-simulator" else "arm64-apple-tvos",
                        if (isUikitSim) "-mappletvsimulator-version-min=12.0" else "-mappletvos-version-min=12.0" ,
                        "-isysroot", if (isUikitSim) tvSimSdk else tvOsSdk,
                    )
                    Arch.X64 -> arrayOf(
                        "-target", "x86_64-apple-tvos-simulator",
                        "-mappletvsimulator-version-min=12.0",
                        "-isysroot", tvSimSdk
                    )
                    else -> throw GradleException("Unsupported arch: $arch")
                }
                flags.set(listOf(
                    *tvosArchFlags,
                    *buildType.clangFlags,
                    "-stdlib=libc++",
                    *skiaPreprocessorFlags(OS.TVOS, buildType),
                ))
            }
            OS.MacOS -> {
                compiler.set(project.appleToolchainExecutableOrDefault("clang++", compiler.get()))
                flags.set(listOf(
                    *project.appleMacOsSdkFlags().toTypedArray(),
                    *buildType.clangFlags,
                    *skiaPreprocessorFlags(OS.MacOS, buildType),
                    when(arch) {
                        Arch.Arm64 -> "-arch arm64"
                        Arch.X64 -> "-arch x86_64"
                        else -> error("Unexpected arch: $arch for $os")
                    }
                ))
            }
            OS.Linux -> {
                val archFlags = if (arch == Arch.Arm64) arrayOf(
                    // Always inline atomics for ARM64 to prevent linking incompatibility issues after updating GCC to 10
                    "-mno-outline-atomics",
                ) else arrayOf()
                val linuxFlags = mutableListOf(
                    *buildType.clangFlags,
                    "-fPIC",
                    "-fno-rtti",
                    "-fno-exceptions",
                    "-fvisibility=hidden",
                    "-fvisibility-inlines-hidden",
                    *archFlags,
                    *skiaPreprocessorFlags(OS.Linux, buildType)
                )
                // Add sysroot for ARM64 cross-compilation
                if (arch == Arch.Arm64 && hostArch != Arch.Arm64) {
                    linuxFlags.add(0, "--sysroot=/opt/arm-gnu-toolchain/aarch64-none-linux-gnu/libc")
                } else if (arch == Arch.X64) {
                    // Prefer Kotlin/Native's bundled GCC 8.3 / glibc 2.19 sysroot so C++ bridges
                    // do not emit newer libstdc++/glibc symbols absent from K/N's linker sysroot.
                    findKonanLinuxX64Toolchain()?.let { (compilerBin, gccDir) ->
                        compiler.set(compilerBin.absolutePath)
                        val sysroot = gccDir.resolve("x86_64-unknown-linux-gnu/sysroot")
                        if (compilerBin.name.contains("clang")) {
                            linuxFlags.add(0, "--gcc-toolchain=${gccDir.absolutePath}")
                            if (sysroot.isDirectory) {
                                linuxFlags.add(1, "--sysroot=${sysroot.absolutePath}")
                            }
                        }
                        val compatIncludeDir = project.rootProject.projectDir.resolve("src/nativeJsMain/cpp/linux_compat")
                        if (compatIncludeDir.isDirectory) {
                            linuxFlags.add("-idirafter")
                            linuxFlags.add(compatIncludeDir.absolutePath)
                        }
                        linuxFlags.add("-idirafter")
                        linuxFlags.add("/usr/include")
                    }
                }
                flags.set(linuxFlags)
            }
            OS.Windows -> {
                compiler.set(findWindowsLlvmTool(compilerForTarget(os, arch)))
                includeHeadersNonRecursive(windowsSdkPaths.includeDirs)
                includeHeadersNonRecursive(unpackedSkia.resolve("third_party/externals/angle2/include"))
                includeHeadersNonRecursive(unpackedSkia.resolve("src/gpu"))
                val targetArgs = if (arch == Arch.Arm64) arrayOf("/clang:--target=arm64-windows") else arrayOf()
                flags.set(listOf(
                    "/nologo",
                    *buildType.winCompilerFlags,
                    "/utf-8",
                    "/GR-",
                    "/FS",
                    "/MT",
                    *targetArgs,
                    *skiaPreprocessorFlags(OS.Windows, buildType),
                    "-DSKIKO_NATIVE_DLL_EXPORT",
                ))
            }
            else -> throw GradleException("$os not yet supported")
        }

        val srcDirs = projectDirs("src/commonMain/cpp/common", "src/nativeNativeJs/cpp", "src/nativeJsMain/cpp") +
                (if (os == OS.Windows) projectDirs("src/mingwMain/cpp") else emptyList()) +
                if (skiko.includeTestHelpers) projectDirs("src/nativeJsTest/cpp") else emptyList()
        sourceRoots.set(srcDirs)

        includeHeadersNonRecursive(projectDir.resolve("src/nativeJsMain/cpp"))
        includeHeadersNonRecursive(projectDir.resolve("src/commonMain/cpp/common/include"))
        if (kind == SkikoModuleKind.EXTENSION) {
            val coreProjectDir = project.rootProject.projectDir
            includeHeadersNonRecursive(coreProjectDir.resolve("src/nativeJsMain/cpp"))
            includeHeadersNonRecursive(coreProjectDir.resolve("src/commonMain/cpp/common/include"))
        }
        includeHeadersNonRecursive(skiaHeadersDirs(unpackedSkia))
    }
}

fun configureCinterop(
    cinteropName: String,
    os: OS,
    arch: Arch,
    target: KotlinNativeTarget,
    targetString: String,
    linkerOpts: List<String>,
) {
    val tasks = target.project.tasks
    val taskNameSuffix = joinToTitleCamelCase(os.idWithSuffix(isUikitSim = target.isUikitSimulator()), arch.id)
    val writeCInteropDef = tasks.register("writeCInteropDef$taskNameSuffix", WriteCInteropDefFile::class.java) {
        this.linkerOpts.set(linkerOpts)
        outputFile.set(project.layout.buildDirectory.file("cinterop/$targetString/$cinteropName.def"))
    }
    tasks.withType(CInteropProcess::class.java).configureEach {
        if (konanTarget == target.konanTarget) {
            dependsOn(writeCInteropDef)
        }
    }
    target.compilations.getByName("main") {
        cinterops.create(cinteropName).apply {
            definitionFile.set(writeCInteropDef.flatMap { it.outputFile })
        }
    }
}

fun SkikoProjectContext.configureNativeTarget(
    os: OS,
    arch: Arch,
    target: KotlinNativeTarget,
    coreNativeSymbolSourcesFor: ((OS, Arch, Boolean) -> Configuration)? = null
) = with(this.project) {
    if (!os.isCompatibleWithHost) return

    if (kind != SkikoModuleKind.EXTENSION) {
        target.generateVersion(os, arch, skiko)
    }
    val isUikitSim = target.isUikitSimulator()

    val targetString = "${os.idWithSuffix(isUikitSim = isUikitSim)}-${arch.id}"

    val unzipper = registerOrGetSkiaDirProvider(os, arch, isUikitSim)
    val unpackedSkia = unzipper.get()
    val skiaDir = unpackedSkia.absolutePath

    val bridgesLibrary = layout.buildDirectory.file("nativeBridges/static/$targetString/$nativeBridgesLibPrefix-$targetString.a")
    val bridgesLibraryPath = bridgesLibrary.get().asFile.absolutePath

    // For iOS/tvOS we patch every library so that public Skia symbols are
    // renamed, preventing conflicts when multiple Skia copies are present in
    // the same app binary. Many C++ Itanium-mangled symbols are rewritten by
    // inserting the `skiko` namespace into the mangled name; C symbols and
    // unsupported shapes fall back to a "_skiko" suffix.
    val requiresSymbolPatching = os == OS.IOS || os == OS.TVOS
    val patchedLibsDir = layout.buildDirectory.dir("nativeBridges/patched/$targetString").get().asFile

    val skiaBinDir = "$skiaDir/out/${buildType.id}-$targetString"
    val resolvedBinaryInputs = resolveBinaryInputs(os, arch, TargetEnv.NATIVE, skiaBinDir)
    val nativeArchives = resolvedBinaryInputs.staticArchivePaths.distinct()

    if (os == OS.Windows) {
        val crossCompileTask = compileNativeBridgesTask(os, arch, isUikitSim = isUikitSim)
        val dllFileName = "$libBaseName-native-${os.id}-${arch.id}${os.dynamicLibExt}"
        val linkDllTask = project.registerSkikoTask<LinkSkikoTask>("linkNativeBridges", os, arch) {
            dependsOn(unzipper, crossCompileTask)
            buildTargetOS.set(os)
            buildTargetArch.set(arch)
            buildVariant.set(buildType)
            linker.set(findWindowsLlvmTool(linkerForTarget(os, arch)))
            libOutputFileName.set(dllFileName)
            libDirs.set(windowsSdkPaths.libDirs)
            libFiles = project.files(nativeArchives)
            objectFiles = project.fileTree(crossCompileTask.map { it.outDir.get() }) {
                include("**/*.o")
            }
            val winFlags = mutableListOf(
                "/NOLOGO",
                "/DLL",
                "/OPT:REF",
                "/OPT:ICF",
                "/EXPORT:uloc_getDefault_skiko",
                "/EXPORT:uloc_toLanguageTag_skiko",
                "Advapi32.lib",
                "gdi32.lib",
                "Dwmapi.lib",
                "ole32.lib",
                "Propsys.lib",
                "shcore.lib",
                "Shlwapi.lib",
                "user32.lib",
                "winmm.lib",
                "opengl32.lib",
                "d3d12.lib",
                "d3dcompiler.lib",
                "dxgi.lib",
            )
            if (buildType == SkiaBuildType.DEBUG) {
                winFlags.add("/DEBUG")
            }
            winFlags.addAll(resolvedBinaryInputs.dynamicLibNames.map { "$it.lib" })
            winFlags.addAll(resolvedBinaryInputs.linkFlags)
            flags.set(winFlags)
        }

        val dllFileProvider = linkDllTask.map { it.outDir.get().asFile.resolve(dllFileName) }
        val importLibDir = layout.buildDirectory.dir("nativeBridges/windows/$targetString")
        val importLibFileName = "lib$libBaseName-native-${os.id}-${arch.id}.dll.a"
        val defFileName = "$libBaseName-native-${os.id}-${arch.id}.def"

        val generateImportLibTask = project.registerSkikoTask<GenerateWindowsImportLibTask>(
            "generateWindowsImportLib",
            os,
            arch,
        ) {
            dependsOn(linkDllTask)
            dllFile.set(layout.file(dllFileProvider))
            dumpbinExecutable.set(provider { windowsSdkPaths.dumpbin.absolutePath })
            dlltoolExecutable.set(findWindowsLlvmTool("llvm-dlltool.exe"))
            targetArch.set(arch)
            defFile.set(importLibDir.map { it.file(defFileName) })
            importLibFile.set(importLibDir.map { it.file(importLibFileName) })
        }

        val importLibPath = importLibDir.get().file(importLibFileName).asFile.absolutePath

        target.binaries.all {
            freeCompilerArgs += listOf("-include-binary", importLibPath)
            linkTaskProvider.configure {
                dependsOn(generateImportLibTask)
            }
        }

        target.compilations.all {
            compilerOptions.configure {
                freeCompilerArgs.addAll(listOf("-include-binary", importLibPath))
            }
            compileTaskProvider.configure {
                dependsOn(generateImportLibTask)
            }
        }

        val icuDatFile = File("$skiaBinDir/icudtl.dat")
        val testBinary = target.binaries.getTest("DEBUG")
        val stageTestRuntimeTask = project.registerSkikoTask<Copy>("stageNativeTestRuntime", os, arch) {
            dependsOn(linkDllTask, unzipper, testBinary.linkTaskProvider)
            from(dllFileProvider)
            from(icuDatFile)
            into(testBinary.outputDirectory)
        }
        project.tasks.matching { it.name == "${target.name}Test" }.configureEach {
            dependsOn(stageTestRuntimeTask)
        }

        if (kind == SkikoModuleKind.CORE) {
            val runtimeArtifactId = this@configureNativeTarget.artifacts.nativeRuntimeArtifactIdFor(target.name, os, arch)
            val nativeRuntimeJar = project.registerSkikoTask<Jar>("skikoNativeRuntimeJar", os, arch) {
                dependsOn(linkDllTask, unzipper)
                archiveBaseName.set(runtimeArtifactId)
                from(dllFileProvider)
                from(icuDatFile)
            }
            allNativeRuntimeJars[Triple(target.name, os, arch)] = nativeRuntimeJar
        }

        return
    }

    val mergedLinuxArchiveFile = layout.buildDirectory.file(
        "nativeBridges/merged/$targetString/${if (kind == SkikoModuleKind.CORE) "libskia_static.a" else "lib${libBaseName}_static.a"}"
    )

    val allLibraries = when {
        requiresSymbolPatching -> nativeArchives.map { lib ->
            "${patchedLibsDir.absolutePath}/${File(lib).name}"
        } + "${patchedLibsDir.absolutePath}/$nativeBridgesLibPrefix-$targetString.a"
        os == OS.Linux -> listOf(mergedLinuxArchiveFile.get().asFile.absolutePath)
        else -> nativeArchives + bridgesLibraryPath
    }

    val hiddenSymbolsFile = layout.buildDirectory.file(
        "nativeHiddenSymbols/$targetString/${if (os.isLinux) "symbols.map" else "symbols.txt"}"
    )
    val hiddenSymbolSources = if (requiresSymbolPatching) {
        val patchedBaseLibraries = nativeArchives.map { lib -> "${patchedLibsDir.absolutePath}/${File(lib).name}" }
        val patchedBridgeLibrary = "${patchedLibsDir.absolutePath}/${nativeBridgesLibPrefix}-$targetString.a"
        patchedBaseLibraries + patchedBridgeLibrary
    } else {
        nativeArchives
    }
    val hideSkiaSymbols = project.registerSkikoTask<HideSkiaSymbolsTask>(
        "hideSkiaSymbols".withSuffix(isUikitSim = isUikitSim),
        os,
        arch
    ) {
        targetOs.set(os)
        symbolExtractorCommand.set(if (os == OS.IOS || os == OS.TVOS) listOf("xcrun", "nm") else listOf("nm"))
        symbolSourceLibraries.from(hiddenSymbolSources.map { File(it) })
        outputFile.set(hiddenSymbolsFile)
    }

    val linkerFlags = when (os) {
        OS.MacOS -> {
            configureCinterop(cinteropName, os, arch, target, targetString, resolvedBinaryInputs.frameworks)
            mutableListOfLinkerOptions(resolvedBinaryInputs.frameworks + resolvedBinaryInputs.linkFlags + listOf(
                "-unexported_symbols_list",
                hiddenSymbolsFile.get().asFile.absolutePath
            ))
        }
        OS.IOS -> {
            // list of linker options to be included into klib, which are needed for skiko consumers
            // https://github.com/JetBrains/compose-multiplatform/issues/3178
            // Important! Removing or renaming cinterop-uikit publication might cause compile error
            // for projects depending on older Compose/Skiko transitively https://youtrack.jetbrains.com/issue/KT-60399
            configureCinterop("uikit", os, arch, target, targetString, resolvedBinaryInputs.frameworks)
            mutableListOfLinkerOptions(resolvedBinaryInputs.frameworks + resolvedBinaryInputs.linkFlags + listOf(
                "-unexported_symbols_list",
                hiddenSymbolsFile.get().asFile.absolutePath
            ))
        }
        OS.TVOS -> {
            configureCinterop("uikit", os, arch, target, targetString, resolvedBinaryInputs.frameworks)
            mutableListOfLinkerOptions(resolvedBinaryInputs.frameworks + resolvedBinaryInputs.linkFlags + listOf(
                "-unexported_symbols_list",
                hiddenSymbolsFile.get().asFile.absolutePath
            ))
        }
        OS.Linux -> {
            val cinteropLinkerOpts = listOf(
                "-L/usr/lib64",
                "-L/usr/lib/${if (arch == Arch.Arm64) "aarch64" else "x86_64"}-linux-gnu",
            ) + resolvedBinaryInputs.dynamicLibNames.map { "-l$it" } + resolvedBinaryInputs.linkFlags
            configureCinterop(cinteropName, os, arch, target, targetString, cinteropLinkerOpts)
            val options = cinteropLinkerOpts.toMutableList()
            // When cross-compiling for ARM64 from x64, use the ARM toolchain sysroot
            if (arch == Arch.Arm64 && hostArch != Arch.Arm64) {
                // ARM GNU toolchain sysroot paths
                options.add(0, "-L/opt/arm-gnu-toolchain/aarch64-none-linux-gnu/libc/lib64")
                options.add(1, "-L/opt/arm-gnu-toolchain/aarch64-none-linux-gnu/libc/usr/lib64")
            }
            options.add("--version-script=${hiddenSymbolsFile.get().asFile.absolutePath}")
            mutableListOfLinkerOptions(options)
        }
        else -> mutableListOf()
    }
    if (skiko.includeTestHelpers) {
        linkerFlags.addAll(when (os) {
            OS.Linux -> listOf(
                "-linker-option", "-lX11",
                "-linker-option", "-lGLX",
            )
            else -> emptyList()
        })
    }

    // For some reason since 1.8.0 we need to set freeCompilerArgs for binaries AND for compilations
    target.binaries.all {
        freeCompilerArgs += allLibraries.map { listOf("-include-binary", it) }.flatten() + linkerFlags
    }

    target.compilations.all {
        compilerOptions.configure {
            freeCompilerArgs.addAll(
                allLibraries.flatMap { listOf("-include-binary", it) } + linkerFlags
            )
        }
    }

    val crossCompileTask = compileNativeBridgesTask(os, arch, isUikitSim = isUikitSim)

    // TODO: move to LinkSkikoTask.
    val actionName = "linkNativeBridges".withSuffix(isUikitSim = isUikitSim)
    val linkTask = project.registerSkikoTask<Exec>(actionName, os, arch) {
        dependsOn(crossCompileTask)
        val objectFilesDir = crossCompileTask.map { it.outDir.get() }
        val objectFiles = project.fileTree(objectFilesDir) {
            include("**/*.o")
        }
        inputs.files(objectFiles)
        val outDir = layout.buildDirectory.dir("nativeBridges/static/$targetString").get().asFile
        val staticLib = "$nativeBridgesLibPrefix-$targetString.a"
        workingDir = outDir
        when (os) {
            OS.Linux -> {
                executable = if (arch == Arch.Arm64 && hostArch != Arch.Arm64) "aarch64-linux-gnu-ar" else "ar"
                argumentProviders.add { listOf("-crs", staticLib) }
            }
            OS.MacOS, OS.IOS, OS.TVOS -> {
                executable = "libtool"
                argumentProviders.add { listOf("-static", "-o", staticLib) }
            }
            else -> error("Unexpected OS for native bridges linking: $os")
        }
        argumentProviders.add { objectFiles.files.map { it.absolutePath } }
        file(outDir).mkdirs()
        outputs.dir(outDir)
    }

    // For iOS/tvOS: patch all Skia + skiko-bridge symbols after linking.
    // For Linux: merge all static archives + native bridges into one libskia_static.a archive.
    val compilationDependency = when {
        requiresSymbolPatching -> {
            val patchActionName = "patchSkikoSymbols".withSuffix(isUikitSim = isUikitSim)
            val coreSymbolSources = if (kind == SkikoModuleKind.EXTENSION && dependsOnCore) {
                val symbolSources = coreNativeSymbolSourcesFor?.invoke(os, arch, isUikitSim)
                    ?: error("Core native symbol sources must be configured for $os $arch")
                files(symbolSources)
            } else {
                null
            }
            project.registerSkikoTask<PatchSkiaSymbolsTask>(patchActionName, os, arch) {
                dependsOn(unzipper)
                dependsOn(linkTask)
                if (coreSymbolSources != null) {
                    dependsOn(coreSymbolSources)
                }
                skiaLibs.set(nativeArchives.map { File(it) })
                symbolSourceLibs.set(coreSymbolSources ?: project.files())
                skikoBridge.set(File(bridgesLibraryPath))
                outputDir.set(patchedLibsDir)
            }.also { patchTask ->
                if (kind == SkikoModuleKind.CORE) {
                    configureNativeSymbolSourcesElements(os, arch, isUikitSim, nativeArchives + bridgesLibraryPath, patchTask)
                }
            }
        }
        os == OS.Linux -> {
            project.registerSkikoTask<MergeStaticArchivesTask>("mergeStaticArchives", os, arch) {
                dependsOn(unzipper)
                dependsOn(linkTask)
                targetOs.set(os)
                archives.set(nativeArchives.map { File(it) } + File(bridgesLibraryPath))
                output.set(mergedLinuxArchiveFile)
            }
        }
        else -> linkTask
    }

    hideSkiaSymbols.configure {
        dependsOn(unzipper)
        dependsOn(compilationDependency)
    }

    target.compilations.all {
        compileTaskProvider.configure {
            dependsOn(hideSkiaSymbols)
        }
    }
}

fun KotlinMultiplatformExtension.configureIOSTestsWithMetal(project: Project) {
    val metalTestTargets = listOf("iosX64", "iosSimulatorArm64")
    metalTestTargets.forEach { target: String ->
        if (targets.names.contains(target)) {
            val testBinary = targets.getByName<KotlinNativeTarget>(target).binaries.getTest("DEBUG")
            project.tasks.register(target + "TestWithMetal") {
                dependsOn(testBinary.linkTaskProvider)
                doLast {
                    val simulatorIdPropertyKey = "skiko.iosSimulatorUUID"
                    val simulatorId = project.findProperty(simulatorIdPropertyKey)?.toString()
                        ?: error("Property '$simulatorIdPropertyKey' not found. Pass it with -P$simulatorIdPropertyKey=...")

                    project.providers.exec { commandLine("xcrun", "simctl", "boot", simulatorId) }
                    try {
                        project.providers.exec { commandLine("xcrun", "simctl", "spawn", simulatorId, testBinary.outputFile) }
                    } finally {
                        project.providers.exec { commandLine("xcrun", "simctl", "shutdown", simulatorId) }
                    }
                }
            }
        }
    }
}
