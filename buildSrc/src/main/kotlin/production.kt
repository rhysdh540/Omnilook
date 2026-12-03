import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.api.Action
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSet
import org.gradle.process.JavaExecSpec
import xyz.wagyourtail.commonskt.utils.capitalized
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.api.util.MavenCoords
import xyz.wagyourtail.unimined.api.util.UniminedCache
import xyz.wagyourtail.unimined.mclauncher.OperatingSystem
import xyz.wagyourtail.unimined.mclauncher.VersionData
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.runs.RunConfig
import java.net.URI
import java.io.File
import java.security.MessageDigest
import java.util.jar.Manifest
import java.util.zip.ZipFile

class ProductionRun(
    val sourceSet: SourceSet,
    val run: Provider<RunConfig>
)

fun Project.runProduction(
    name: String,
    modJar: Any,
    loader: String = "fabric",
    mods: List<String> = emptyList(),
    installer: String? = null,
    configure: MinecraftEnvironment.() -> Unit
): ProductionRun {
    val sourceSet = sourceSets.create(name)
    sourceSet.java.setSrcDirs(emptyList<String>())
    sourceSet.resources.setSrcDirs(emptyList<String>())

    val modFiles = configurations.create("${name}Mods") {
        isCanBeConsumed = false
        isTransitive = false
    }
    mods.forEach { dependencies.add(modFiles.name, it) }
    val productionMods = files(modJar, modFiles)

    val action: MinecraftEnvironment.() -> Unit = action@{
        configure()
        val btaVanilla = if (loader == "bta") this@runProduction.btaRuntime(this, production = true) else null
        side.set(Side.CLIENT)
        defaultRemapJar.set(false)
        devNamespace.set("official")
        replaceLibraryVersion("org.lwjgl.lwjgl", version = "2.9.4+legacyfabric.18")
        if (loader == "foxloader") replaceLibraryVersion("org.lwjgl", version = "2.9.4+legacyfabric.18")

        val lwjgl2 = loader in listOf("babric", "foxloader") ||
            (loader == "ornithe" && (version.get().startsWith("in-") || version.get().startsWith("inf-"))) ||
            version.get().compareFlexVer("1.13") < 0
        // Snapshot before overriding javaVersion below: requiredJavaVersion
        // intentionally includes javaVersion, so deriving the override lazily
        // from requiredJavaVersion would be circular.
        val requiredJavaVersionInt = requiredJavaVersion.get()
        val requiredJava = if (loader == "bta") JavaVersion.VERSION_17 else JavaVersion.toVersion(requiredJavaVersionInt)
        val upgradeLwjgl3 = !lwjgl2 && requiredJava > JavaVersion.VERSION_1_8 &&
            OperatingSystem.current() == OperatingSystem.OSX && System.getProperty("os.arch") in listOf("aarch64", "arm64") &&
            (mojangVersionData(version.get())?.libraries?.any {
                it.name.startsWith("org.lwjgl:") && it.name.split(':')[2].compareFlexVer("3.3.0") < 0
            } == true)
        if (upgradeLwjgl3) {
            this@runProduction.configurations.named(minecraftLibrariesConfigurationName) {
                withDependencies {
                    val lwjgl = filter { it.group == "org.lwjgl" }
                    removeAll(lwjgl.toSet())
                    lwjgl.filter { (it as ModuleDependency).artifacts.none { artifact -> artifact.classifier?.startsWith("natives-") == true } }
                        .forEach {
                            add(this@runProduction.dependencies.create("org.lwjgl:${it.name}:3.3.3"))
                            add(this@runProduction.dependencies.create("org.lwjgl:${it.name}:3.3.3:natives-macos-arm64"))
                        }
                }
            }
        }

        javaVersion.set(
            if (loader == "bta") 17
            // cleanroom's universal/userdev classes are java-25 bytecode
            // (major 69) regardless of the 1.12.2 version-json floor
            else if (loader == "cleanroom") 25
            else listOf(8, 21, 25).first { it >= requiredJavaVersionInt }
        )

        uniminedRuns.runs.named(runName(environmentId, "prodClient"), Action<RunConfig> {
            additionalRuntimeClasspath.from(productionMods)
            if (btaVanilla != null) additionalRuntimeClasspath.from(btaVanilla)
            workingDirectory.set(this@runProduction.layout.buildDirectory.dir("run/production/$loader/${version.get()}").map { it.asFile.absolutePath })
            if (!lwjgl2) systemProperties.put("java.awt.headless", "true")
            // Snapshot before replacing: `set(jvmArgs.map { ... })` makes the
            // property depend on itself and overflows task-dependency visiting.
            // These are already-materialized launcher flags, not resolving providers.
            val inheritedJvmArgs = jvmArgs.get()
            jvmArgs.set(inheritedJvmArgs.filterNot {
                it.startsWith("-Dfabric.development=") ||
                    it.startsWith("-Dfabric.remapClasspathFile=") ||
                    it.startsWith("-Dfabric.classPathGroups=") ||
                    it.startsWith("-Dloader.development=") ||
                    it.startsWith("-Dloader.remapClasspathFile=") ||
                    it.startsWith("-Dloader.classPathGroups=") ||
                    it.startsWith("-Dfoxloader.dev-mode=") ||
                    it.startsWith("-Dfoxloader.inject-mod=") ||
                    (lwjgl2 && it == "-XstartOnFirstThread") ||
                    (upgradeLwjgl3 && it.startsWith("-Djava.library.path="))
            })
            installer?.let { configureForgeProduction(this@runProduction, this@action, it) }
            beforeRun {
                check(productionMods.files.all { it.isFile }) { "Production mods contain missing files or directories" }
                val modsDir = File(workingDirectory.get()).resolve("mods")
                modsDir.mkdirs()
                val staged = productionMods.files.associateBy {
                    if (it in this@runProduction.files(modJar).files) "omnilook.${if (loader == "liteloader") "litemod" else "jar"}"
                    else if (loader == "forge") "!${it.name}" else it.name
                }
                check(staged.size == productionMods.files.size) { "Production mods have duplicate filenames" }
                val manifest = modsDir.parentFile.resolve(".omnilook-mods")
                if (manifest.exists()) manifest.readLines().filter { it !in staged && File(it).name == it }
                    .forEach { modsDir.resolve(it).delete() }
                staged.forEach { (filename, jar) ->
                    val target = modsDir.resolve(filename)
                    if (jar.canonicalFile != target.canonicalFile) jar.copyTo(target, overwrite = true)
                }
                manifest.writeText(staged.keys.joinToString("\n"))
                logger.lifecycle("Production $loader ${version.get()}: ${staged.keys.joinToString()}")
            }
        })
    }
    when (loader) {
        "foxloader" -> uniminedMinecraft.sourceSet(name).also { it.reindev(Action { }); it.action() }
        "bta" -> uniminedMinecraft.sourceSet(name).also { it.bta(Action { }); it.action() }
        else -> uniminedMinecraft.sourceSet(name).also { it.action() }
    }
    tasks.matching { it.name == "run${runName(name, "prodClient").capitalized()}" }.configureEach {
        group = "runProd"
        description = "Launch Minecraft with the production mod jar"
        dependsOn(productionMods)
    }
    return ProductionRun(sourceSet, uniminedRuns.runs.named(runName(name, "prodClient")))
}

private val os get() = OperatingSystem.current()

fun RunConfig.configureForgeProduction(project: Project, minecraft: MinecraftEnvironment, notation: String) {
    val installer = project.configurations.create("${minecraft.environmentId}Installer") {
        isTransitive = false
        isCanBeConsumed = false
    }
    project.dependencies.add(installer.name, notation)
    beforeRun {
        val coordinates = MavenCoords(notation)
        val installation = project.file(".gradle/production/${coordinates.artifact}/${coordinates.version}")
        val (profile, universalPath) = ZipFile(installer.singleFile).use { zip ->
            val json = parseJson(zip.getInputStream(zip.getEntry("install_profile.json")).reader().readText())
            if ("versionInfo" in json) json.getValue("versionInfo").jsonObject to json.getValue("install").jsonObject.getValue("filePath").jsonPrimitive.content
            else parseJson(zip.getInputStream(zip.getEntry("version.json")).reader().readText()) to null
        }
        val id = profile.getValue("id").jsonPrimitive.content
        val mcVersion = minecraft.version.get()
        check(profile.getValue("inheritsFrom").jsonPrimitive.content == mcVersion) { "$id targets a different Minecraft version than $mcVersion" }
        val clientJar = project.configurations.getByName(minecraft.minecraftRawViewName).singleFile
        val versionJson = installation.resolve("versions/$id/$id.json")
        if (!installation.resolve(".installed").exists()) {
            installation.mkdirs()
            installation.resolve("launcher_profiles.json").writeText("{\"profiles\":{}}")
            val vanilla = installation.resolve("versions/$mcVersion")
            vanilla.mkdirs()
            clientJar.copyTo(vanilla.resolve("$mcVersion.jar"), overwrite = true)
            project.mojangVersionJsonFile(mcVersion)
                .copyTo(vanilla.resolve("$mcVersion.json"), overwrite = true)
            if (universalPath != null) {
                val libraries = VersionData.parse(profile).libraries.filter { it.appliesTo(os, emptySet()) }
                val external = libraries.filterNot { MavenCoords(it.name).group == coordinates.group && MavenCoords(it.name).artifact == coordinates.artifact }
                val resolved = project.configurations.detachedConfiguration(*external.map { project.dependencies.create(it.name) }.toTypedArray())
                    .apply { isTransitive = false }.resolvedConfiguration.resolvedArtifacts
                for (library in libraries) {
                    val dependency = MavenCoords(library.name)
                    val target = installation.resolve("libraries/${dependency.group!!.replace('.', '/')}/${dependency.artifact}/${dependency.version}/${dependency.fileName}")
                    target.parentFile.mkdirs()
                    if (dependency.group == coordinates.group && dependency.artifact == coordinates.artifact) {
                        ZipFile(installer.singleFile).use { zip -> zip.getInputStream(zip.getEntry(universalPath)).use { input ->
                            target.outputStream().use { input.copyTo(it) }
                        } }
                    } else {
                        resolved.single { it.moduleVersion.id.group == dependency.group && it.name == dependency.artifact && it.classifier == dependency.classifier }
                            .file.copyTo(target, overwrite = true)
                    }
                }
                versionJson.parentFile.mkdirs()
                versionJson.writeText(profile.toString())
            } else {
                val main = ZipFile(installer.singleFile).use { zip ->
                    zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).use { Manifest(it).mainAttributes.getValue("Main-Class") }
                }
                project.providers.javaexec(Action<JavaExecSpec> {
                    classpath = installer
                    mainClass.set(main)
                    jvmArgs("-Djava.awt.headless=true")
                    args("--installClient", installation.absolutePath)
                    workingDir(installation)
                }).result.get().assertNormalExitValue()
            }
            check(versionJson.isFile) { "Installer did not create $versionJson" }
        }
        val installed = VersionData.parse(parseJson(versionJson.readText()))
        val libraries = installed.libraries.filter { it.appliesTo(os, emptySet()) }
        val installedFiles = libraries.map { library ->
            val path = MavenCoords(library.name).let {
                "${it.group!!.replace('.', '/')}/${it.artifact}/${it.version}/${it.fileName}"
            }
            installation.resolve("libraries/$path")
        }
        check(installedFiles.all { it.isFile }) { "Installed production libraries are missing: ${installedFiles.filterNot { it.isFile }}" }
        installation.resolve(".installed").writeText(id)
        val replacedModules = libraries.map { MavenCoords(it.name).let { c -> Triple(c.group, c.artifact, c.classifier) } }
        val replacedFiles = project.configurations.getByName(minecraft.minecraftLibrariesConfigurationName)
            .resolvedConfiguration.resolvedArtifacts.filter {
                Triple(it.moduleVersion.id.group, it.name, it.classifier) in replacedModules
            }.map { it.file }
        additionalRuntimeClasspath.setFrom(project.files(installedFiles) + (additionalRuntimeClasspath - project.files(replacedFiles)))
        mainClass.set(installed.mainClass ?: error("no mainClass in installed version json"))
        setProperty("library_directory") { installation.resolve("libraries").absolutePath }
        setProperty("version_name") { id }
        setProperty("classpath_separator") { File.pathSeparator }
        if (installed.minecraftArguments != null) {
            setProperty("assets_index_name") { installed.assetIndex?.id ?: "" }
            setProperty("version_type") { "release" }
            programArgs.addAll(installed.minecraftArguments!!.split(' '))
        } else {
            val arguments = installed.arguments
            programArgs.addAll(arguments?.game.orEmpty().filter { it.appliesTo(os, emptySet()) }.flatMap { it.value })
            jvmArgs.addAll(arguments?.jvm.orEmpty().filter { it.appliesTo(os, emptySet()) }.flatMap { it.value }.map {
                if (it.startsWith("-DignoreList=")) "$it,${clientJar.name}" else it
            })
        }
        check(jvmArgs.get().none { it.contains("deobfuscatedEnvironment=true") || it.contains("launchTarget=forgeclientuserdev") })
    }
}

fun MinecraftEnvironment.ornitheMetadata() {
    // gen2-only ids (in-*/inf-*) aren't in Mojang's manifest; the
    // ornithe loader contributes `libraryOverlays` for the gen2 libs.
    manifestUrls.add("https://ornithemc.net/mc-versions/gen2/version_manifest.json")
}

fun Project.btaRuntime(environment: MinecraftEnvironment, production: Boolean = false): File? {
    val os = when (OperatingSystem.current()) {
        OperatingSystem.OSX -> "macos"
        OperatingSystem.WINDOWS -> "windows"
        else -> "linux"
    }
    val arch = System.getProperty("os.arch")
    val suffix = when {
        arch in listOf("aarch64", "arm64") -> "-arm64"
        arch.startsWith("arm") -> "-arm32"
        os == "windows" && arch in listOf("x86", "i386", "i686") -> "-x86"
        else -> ""
    }
    listOf("lwjgl", "lwjgl-glfw", "lwjgl-openal", "lwjgl-opengl", "lwjgl-stb").forEach {
        dependencies.add(environment.minecraftLibrariesConfigurationName, "org.lwjgl:$it:3.3.3:natives-$os$suffix")
    }
    if (!production) listOf(
        "com.paulscode:soundsystem:20120107",
        "com.paulscode:codecjorbis:20101023",
        "com.paulscode:codecwav:20101023"
    ).forEach { dependencies.add(environment.minecraftLibrariesConfigurationName, it) }
    // BTA 8 bundles LWJGL 3, but its launcher manifest still lists LWJGL 2 libraries.
    // `libraryFilter` (not a `withDependencies` removeAll on minecraftLibraries):
    // the declared-libraries set feeds the bundled-library strip, so
    // dropping these coords must propagate there too — otherwise the
    // jar's bundled copies (org.lwjgl.input) strip out with nothing
    // riding the classpath to replace them.
    environment.libraryFilter { dep ->
        dep.group !in setOf("org.lwjgl.lwjgl", "net.java.jinput", "net.java.jutils", "net.sf.jopt-simple") &&
            !(dep.group == "net.minecraft" && dep.name == "launchwrapper") &&
            !(dep.group == "org.ow2.asm" && dep.name == "asm-all") &&
            !(production && dep.group in setOf("org.jetbrains", "io.github.llamalad7"))
    }
    return if (production) cachedDownload(
        URI.create("https://piston-data.mojang.com/v1/objects/43db9b498cb67058d2e12d394e6507722e71bb45/client.jar"),
        sha1 = "43db9b498cb67058d2e12d394e6507722e71bb45",
        size = 1465375
    ) else null
}

/** Download [url] into unimined's global cache, verifying sha1/size when given. */
fun Project.cachedDownload(url: URI, cachePath: File? = null, sha1: String? = null, size: Long? = null): File {
    val target = cachePath ?: UniminedCache.global(this)
        .resolve("omnilook/${url.path.substringAfterLast('/')}")
        .toFile()
    if (!target.isFile) {
        target.parentFile.mkdirs()
        url.toURL().openStream().use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
    }
    if (sha1 != null) {
        val digest = MessageDigest.getInstance("SHA-1")
        target.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual == sha1) { "sha1 mismatch for $url: expected $sha1, got $actual" }
    }
    if (size != null) check(target.length() == size) { "size mismatch for $url" }
    return target
}

private fun parseJson(text: String): JsonObject =
    Json.parseToJsonElement(text).jsonObject

/** The vanilla version json for [mcVersion], fetched from Mojang's
 *  manifest chain (cached). */
fun Project.mojangVersionJsonFile(mcVersion: String): File {
    val manifest = cachedDownload(URI.create("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"))
    val entry = parseJson(manifest.readText())
        .getValue("versions").jsonArray.firstOrNull { it.jsonObject.getValue("id").jsonPrimitive.content == mcVersion }
        ?: error("no mojang version json for $mcVersion")
    return cachedDownload(URI.create(entry.jsonObject.getValue("url").jsonPrimitive.content))
}

/** Parsed [VersionData] for a Mojang-listed version, or null. */
fun Project.mojangVersionData(mcVersion: String): VersionData? = runCatching {
    VersionData.parse(parseJson(mojangVersionJsonFile(mcVersion).readText()))
}.getOrNull()
