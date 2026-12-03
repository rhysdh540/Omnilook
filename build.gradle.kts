@file:Suppress("UnstableApiUsage")

import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.mapping.tree.graft

plugins {
    java
    id("xyz.wagyourtail.unimined") version "2.1.1"
}

group = "dev.rdh"
version = prop("mod_version")
base.archivesName = "omnilook"

java.toolchain {
    languageVersion = JavaLanguageVersion.of(25)
}

repositories {
    mavenCentral()
    exclusiveContent {
        forRepository {
            maven("https://repo.polyfrost.org/releases") {
                metadataSources { mavenPom(); artifact(); ignoreGradleMetadataRedirection() }
            }
        }
        filter { includeGroup("org.polyfrost.oneconfig") }
    }
    exclusiveContent {
        forRepository { maven("https://repo.mumfrey.com/content/repositories/snapshots") }
        filter { includeModule("com.mumfrey", "liteloader") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.cleanroommc.com") }
        filter { includeGroup("zone.rong") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.thesignalumproject.net/infrastructure") }
        filter { includeVersionByRegex("net.fabricmc", "fabric-loader", ".*-bta\\..*") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.thesignalumproject.net/releases") }
        filter { includeGroup("turniplabs") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.terraformersmc.com/releases") }
        filter { includeVersionByRegex("com.terraformersmc", "modmenu", "(?!0\\.5\\.0\\+mc).*") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.isxander.dev/releases") }
        filter { includeGroup("dev.isxander") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.shedaniel.me") }
        filter { includeGroupAndSubgroups("me.shedaniel") }
    }
    exclusiveContent {
        forRepository { maven("https://maven.ornithemc.net/releases") }
        filter {
            includeGroup("net.ornithemc")
            includeVersionByRegex("com.terraformersmc", "modmenu", "0\\.5\\.0\\+mc.*")
        }
    }
    exclusiveContent {
        forRepository { maven("https://maven.taumc.org/releases") }
        filter { includeGroup("dev.rdh") }
    }
    exclusiveContent {
        forRepository { maven("https://repo.sleeping.town") }
        filter { includeGroup("com.unascribed") }
    }
}

// ---------------------------------------------------------------------------
// version-catalog helpers: every version routes through gradle.properties
// ---------------------------------------------------------------------------

fun prop(key: String): String = providers.gradleProperty(key).get()
fun propn(key: String): String? = providers.gradleProperty(key).orNull

// ---------------------------------------------------------------------------
// mapping recipes — the three chains this project compiles against
// ---------------------------------------------------------------------------

/** Modern versions: official-mojmap (+ parchment when the env pins one). */
fun MinecraftEnvironment.mojmapMappings(key: String) {
    if (!obfuscated.get()) return
    mappings {
        mojmap()
        propn("${key}_parchment_version")?.let { parchment(it) }
    }
    devNamespace.set("mojmap")
}

/** Legacy versions: ornithe calamus-gen2 + feather — the union mod's legacy lingua franca. */
fun MinecraftEnvironment.featherMappings(key: String) {
    mappings {
        ornitheGenVersion = 2
        calamus()
        feather(propn("${key}_feather_version") ?: prop("feather_version"))
    }
    devNamespace.set("featherGen2")
}

/** MCP-era: searge + mcp snapshot. */
fun MinecraftEnvironment.mcpMappings(key: String) {
    mappings {
        searge()
        mcp(propn("${key}_mcp_channel") ?: "snapshot", prop("${key}_mcp_version"))
    }
    devNamespace.set("mcp")
}

/** Forge patches feather lacks on 1.12/1.13 — minecart speed hook. */
fun xyz.wagyourtail.unimined.mapping.MappingsSpecImpl.forge112Stubs() {
    stubs("searge", "calamusGen2") {
        c("net/minecraft/entity/item/EntityMinecart") {
            m("getMaxSpeed;()D", "getMaxSpeedForge")
        }
    }
}

/** Forge 1.7.10 registry shim feather lacks. */
fun xyz.wagyourtail.unimined.mapping.MappingsSpecImpl.forge17Stubs() {
    stubs("searge", "featherGen2") {
        val cls = "cpw/mods/fml/common/registry/FMLControlledNamespacedRegistry"
        c(cls, cls) {
            m("get;(I)Ljava/lang/Object;", "getControlled")
            m("get;(Ljava/lang/String;)Ljava/lang/Object;", "getControlled")
        }
    }
}

// ---------------------------------------------------------------------------
// cross-era dev bridge: lexforge13 runs the lexforge16 entrypoint slice.
// No single mapping spans 1.16.5->1.13.2, but both trees share the
// version-stable `searge` column — graft them into a one-hop mojmap->feather
// tree, remap the compiled slice with it, and feed the exploded output to
// lexforge13's mod group.
// ---------------------------------------------------------------------------

val lexforge16UnionJar by tasks.registering(Jar::class) {
    from(sourceSets.maybeCreate("lexforge16").output)
    destinationDirectory.set(layout.buildDirectory.dir("remapped"))
    archiveFileName.set("lexforge16-mojmap.jar")
}

val graftedBundle = layout.buildDirectory.file("remapped/lexforge16-mojmap-to-feather.bundle")
val graftLexforge16ToFeather by tasks.registering {
    val bundle16 = uniminedMinecraft.mappingBundle("lexforge16", "mojmap", "searge")
    val bundle13 = uniminedMinecraft.mappingBundle("lexforge13", "searge", "feather")
    inputs.files(bundle16, bundle13)
    outputs.file(graftedBundle)
    doLast {
        val t16 = xyz.wagyourtail.unimined.api.mapping.SerializedMappingData.readEither(bundle16.get().asFile.toPath())
            .view(xyz.wagyourtail.unimined.mapping.MappingTree::class.java) ?: error("lexforge16 bundle has no MappingTree view")
        val t13 = xyz.wagyourtail.unimined.api.mapping.SerializedMappingData.readEither(bundle13.get().asFile.toPath())
            .view(xyz.wagyourtail.unimined.mapping.MappingTree::class.java) ?: error("lexforge13 bundle has no MappingTree view")
        val grafted = t16.graft(
            t13,
            xyz.wagyourtail.unimined.mapping.Namespace("searge"),
            xyz.wagyourtail.unimined.mapping.Namespace("mojmap"),
            xyz.wagyourtail.unimined.mapping.Namespace("feather"),
        )
        grafted.addNamespaces(t16.namespaces.toList())
        val out = graftedBundle.get().asFile.toPath()
        if (xyz.wagyourtail.unimined.api.mapping.SerializedMappingData.write(
                xyz.wagyourtail.unimined.api.mapping.UmlMappingData(grafted), out).isEmpty()) {
            xyz.wagyourtail.unimined.api.mapping.MappingBundle.capture("mojmap", "feather", grafted).write(out)
        }
    }
}

val remapLexforge16For13 = uniminedRemap.artifact("Lexforge16ToFeather") {
    input.set(lexforge16UnionJar.flatMap { it.archiveFile })
    mappings.set(graftLexforge16ToFeather.map { graftedBundle.get() })
    from.set("mojmap")
    to.set("feather")
    classpath.from(
        provider { configurations.named("lexforge16MinecraftDev").get() },
        provider { configurations.named("lexforge13MinecraftDev").get() },
    )
}

val extractLexforge16For13 by tasks.registering(Sync::class) {
    from(zipTree(remapLexforge16For13.flatMap { it.outputArtifact }))
    into(layout.buildDirectory.dir("remapped/lexforge16-for-lexforge13"))
}

// compile-only stand-ins for era machinery (old/new FML, liteloader, rift...)
sourceSets.create("stubs")

// ---------------------------------------------------------------------------
// the matrix
// ---------------------------------------------------------------------------

// hand-maintained loader metadata in src/main/resources stays authoritative
// (one union jar, one metadata set — generated per-env descriptors don't apply),
// and no env inherits main: each era is a self-contained game/loader/mapping
// composition, main only contributes mod *output* through the mods groups.
// Registered ahead of env creation — reading an env's spec materializes the
// implicit-parent edge eagerly otherwise.
uniminedMinecraft.environments.configureEach {
    emitLoaderMetadata.set(false)
}

unimined {
    minecraft {
        // `main` is the union mod's shared, loader-agnostic code — it carries
        // no net.minecraft references (those live in per-era slices) and is
        // compiled against src/stubs. The pin exists so environment resolution
        // has a concrete game to wire; it never launches alone.
        version.set("1.12.2")
        side.set(Side.CLIENT)

        // one mod unit: era members stitch around main through membership.
        // compile access to main is intended — main is disciplined
        // minecraft-independent shared code (compiled against src/stubs),
        // so its output is namespace-free and safe on every era compile
        // classpath; slices still never compile against *each other's*
        // output (reflective dispatch); the unit owns the mod identity once
        val unit = common("main") {
            mods {
                maybeCreate("omnilook").sourceSet("main")
            }
        }

        fun env(name: String, versionKey: String = "${name}_minecraft_version", action: MinecraftEnvironment.() -> Unit = {}) {
            unit.minecraft(name) {
                version.set(prop(versionKey))
                action()
            }
        }

        // -- loaderless reference slice: the modern implementations compile here --
        env("mojmap") {
            modSourceNamespaces.set(listOf("mojmap"))
            mojmapMappings("mojmap")
        }

        // -- modern loaders --
        env("neoforge") {
            mojmapMappings("neoforge")
            side.set(Side.MERGED) // forge/neoforge dev envs are merged-side in
            // practice; without the pin they'd inherit main's CLIENT (an
            // artifact of main's 1.12.2 pin) and land on the installer
            // split-side binpatch chain, whose byte-exactness contract
            // currently fails — see progress-2.0-completion.md
            neoForge(prop("neoforge_version"))
            compose("mojmap") { compile = true; checks = "off" }
            dependencies {
                modImplementation("me.shedaniel.cloth:cloth-config-neoforge:15.0.140")
                (modImplementation("dev.isxander:yet-another-config-lib:3.6.1+1.21-neoforge") as ModuleDependency)
                    .exclude("thedarkcolour", "kotlinforforge-neoforge")
            }
        }
        env("fabric") {
            mojmapMappings("fabric")
            fabric(prop("fabricloader_version"))
            compose("mojmap") { compile = true; checks = "off" }
        }
        env("intermediaryfabric") {
            mojmapMappings("intermediaryfabric")
            fabric(prop("fabricloader_version"))
            dependencies {
                compileOnly("org.spongepowered:mixin:${prop("mixin_version")}")
                implementation("dev.rdh:modmenu-legacy-compat-stub:1.0")
                modImplementation("dev.isxander:yet-another-config-lib:3.8.1+1.21.11-fabric")
                modImplementation("me.shedaniel.cloth:cloth-config-fabric:15.0.140")
                modImplementation("com.terraformersmc:modmenu:17.0.1")
            }
        }
        env("quilt") {
            mojmapMappings("quilt")
            quilt(prop("quilt_loader_version"))
            dependencies {
                compileOnly("org.spongepowered:mixin:${prop("mixin_version")}")
                implementation("dev.rdh:modmenu-legacy-compat-stub:1.0")
                modImplementation("dev.isxander:yet-another-config-lib:3.8.1+1.21.11-fabric")
                modImplementation("me.shedaniel.cloth:cloth-config-fabric:15.0.140")
                modImplementation("com.terraformersmc:modmenu:17.0.1")
            }
        }

        // -- legacy fabric family --
        env("legacyfabric") {
            featherMappings("legacyfabric")
            legacyFabric(prop("fabricloader_version"))
            dependencies {
                modImplementation("net.legacyfabric.legacy-fabric-api:legacy-fabric-keybindings-api-v1-common:1.1.1+886a9446331c")
            }
        }
        env("ornithe") {
            side.set(Side.CLIENT)
            featherMappings("ornithe")
            manifestUrls.add("https://ornithemc.net/mc-versions/gen2/version_manifest.json")
            ornitheFabric(prop("fabricloader_version"))
            dependencies {
                modImplementation("net.ornithemc.osl-gen2:core:0.11.0+mc14w27a-mc1.14.4")
                modImplementation("net.ornithemc.osl-gen2:keybinds:0.3.0+mc17w16a-mc1.12.2")
            }
        }
        env("babric") {
            mappings {
                nostalgia(prop("babric_nostalgia_version"))
            }
            babric(prop("babric_loader_version"))
        }

        // -- forge, userdev era --
        env("lexforge") {
            mojmapMappings("lexforge")
            side.set(Side.MERGED) // forge/neoforge dev envs are merged-side in
            // practice; without the pin they'd inherit main's CLIENT (an
            // artifact of main's 1.12.2 pin) and land on the installer
            // split-side binpatch chain, whose byte-exactness contract
            // currently fails — see progress-2.0-completion.md
            forge(prop("lexforge_version"))
            compose("mojmap") { compile = true; checks = "off" }
        }
        env("lexforge20") {
            mojmapMappings("lexforge20")
            forge(prop("lexforge20_version"))
            dependencies {
                modImplementation("me.shedaniel.cloth:cloth-config-forge:11.1.136")
            }
        }
        env("lexforge16") {
            mojmapMappings("lexforge16")
            forge(prop("lexforge16_version"))
            dependencies {
                modImplementation("me.shedaniel.cloth:cloth-config-forge:4.17.132")
            }
        }

        // -- forge, LaunchWrapper era (feather-named dev, srg prod) --
        env("lexforge13") {
            featherMappings("lexforge13")
            mappings { forge112Stubs() }
            forge(prop("lexforge13_version"))
            dependencies {
                compileOnly("org.spongepowered:mixin:${prop("mixin_version")}")
                compileOnly("org.ow2.asm:asm-tree:${prop("asm_version")}")
                compileOnly("io.github.llamalad7:mixinextras-common:0.3.6")
            }
            mods {
                // the era entrypoint (Forgelook16) lives in the lexforge16 slice;
                // the grafted-remap output above bridges it into this env's runtime
                maybeCreate("omnilook").modFiles(extractLexforge16For13)
            }
        }
        env("lexforge12") {
            featherMappings("lexforge12")
            side.set(Side.MERGED) // forge/neoforge dev envs are merged-side in
            // practice; without the pin they'd inherit main's CLIENT (an
            // artifact of main's 1.12.2 pin) and land on the installer
            // split-side binpatch chain, whose byte-exactness contract
            // currently fails — see progress-2.0-completion.md
            mappings { forge112Stubs() }
            forge(prop("lexforge12_version"))
            dependencies {
                compileOnly("org.spongepowered:mixin:${prop("mixin_version")}")
                compileOnly("org.ow2.asm:asm-tree:${prop("asm_version")}")
                compileOnly("io.github.llamalad7:mixinextras-common:0.5.0-rc.1")
                modRuntimeOnly("maven.modrinth:mixinbooter:6jJK1B2d")
            }
        }
        env("cleanroom") {
            compose("lexforge12") { checks = "off" } // cleanroom is a forge
            // reimplementation — cross-loader-by-name but semantically the
            // same family; curated composition opts out of validation
            side.set(Side.MERGED) // same as the forge pins — dev envs are
            // merged-side; inheriting main's CLIENT lands on a split-side
            // binpatch chain cleanroom's packaging doesn't support
            featherMappings("cleanroom")
            mappings { forge112Stubs() }
            // the mixin plugin's "LexForge12" platform detection matches cleanroom
            // unchanged — the lexforge12 era slice rides in as part of the mod
            mods {
                maybeCreate("omnilook").sourceSet("lexforge12")
            }
            cleanroom(prop("cleanroom_version"))
        }
        env("lexforge7") {
            compose("lexforge12") { checks = "off" }
            featherMappings("lexforge7")
            mappings { forge17Stubs() }
            mods {
                maybeCreate("omnilook").sourceSet("lexforge12")
            }
            // 1.7.10's dead twitch streaming integration is unmirrorable
            libraryFilter { it.group != "tv.twitch" }
            forge(prop("lexforge7_version"))
            dependencies {
                modRuntimeOnly("com.github.LegacyModdingMC.UniMixins:unimixins-all-1.7.10:0.1.14")
            }
        }

        // -- other tweaker-era loaders --
        env("rift") {
            featherMappings("rift")
            manifestUrls.add("https://skyrising.github.io/mc-versions/manifest/f/f/8444b7446a793191e0c496bba07ac41ff17031/1.13.2.json")
            rift(prop("rift_minecraft_version"))
            dependencies {
                compileOnly(project.sourceSets.named("stubs").get().output)
            }
        }
        env("liteloader") {
            side.set(Side.CLIENT)
            mcpMappings("liteloader")
            liteloader(prop("liteloader_version"))
        }
        env("nil") {
            side.set(Side.CLIENT)
            featherMappings("nil")
            nil(prop("nilloader_version"))
        }

        // -- jar-mod era --
        env("bta", "bta_version") {
            side.set(Side.CLIENT)
            bta { }
            loader("bta-babric", prop("bta_loader_version"))
            javaVersion.set(21)
            // no handwritten runtime config: conversion era knowledge
            // owns the lwjgl3 doc swap (era-gated >= 7.3 — 8.0.1's
            // manifest is verified just as stale), the resolution-level
            // legacy filter, and the paulscode extraLibraries
        }
        env("reindev", "reindev_version") {
            side.set(Side.CLIENT)
            reindev { }
            // generated metadata is correct here despite the project-wide
            // hand-maintained union set: reindev is a manifest-attribute
            // loader whose era jar boots standalone — the emitter stamps
            // mod{} identity, derives ClientMod by scanning compiled classes
            // for the foxloader Mod base + ClientMod marker, and picks the
            // sided mixin attr from the env side
            emitLoaderMetadata.set(true)
            foxLoader("")
            dependencies {
                implementation("org.semver4j:semver4j:5.3.0")
                implementation("net.fabricmc:sponge-mixin:0.15.0+mixin.0.8.7")
                implementation("io.github.llamalad7:mixinextras-common:0.4.0")
                implementation("org.apache.commons:commons-lang3:3.3.2")
            }
        }
    }

    mod {
        id.set("omnilook")
        name.set(prop("mod_name"))
        description.set(prop("mod_description"))
        url.set(prop("mod_github"))

    }

    packaging {
        // project-wide compression cascade: pure size operations — json
        // whitespace minified; nested jar internals STORED so the outer
        // pass compresses their content exactly once (boot-verified
        // fabric-loader tolerance 2026-12-02)
        compression {
            jsonMinify()
            deflate("insane")
            nestedEntries {
                deflate("store")
            }
        }
        // one union artifact across every era: fabric-family slices nest
        // (their runtime namespaces differ), everything else flattens.
        // the chimera's only declaration is its existence: content unions
        // the era jars, metadata unions their generated manifests (first-wins)
        chimeraJar {
        }
    }
}

// production jar surfaces: the core namespace remap plus mod-artifact
// rewriting — no refmaps (the mixin plugin dispatches per-platform at
// runtime), mixinextras static tables on for the slices that use them
uniminedMinecraft.environments.configureEach {
    uniminedRemap.jar(name, Action<xyz.wagyourtail.unimined.remap.RemapSurfaceSpec> {
        remap()
        modArtifacts(action = Action<xyz.wagyourtail.unimined.remap.ModArtifactsStepSpec> {
            disableRefmap()
            enableMixinExtra()
        })
    })
}

// INTERIM (megaplan Phase 4 — packaging layer — not yet implemented):
// the lint's two remaining findings are true positives blocked on Phase 4
// jarLint strict: the modmenu entrypoint resolves because ModMenuCompat is
// build-time ASM-generated into the jar (see generateClasses below) — the
// last WARN interim evaporated 2026-12-03. nil keeps its own per-task
// downgrade (union-metadata contract, below).
uniminedRemap.checks {
    jarLint = xyz.wagyourtail.unimined.api.spec.CheckLevel.ERROR
}

// nil's discovery model requires the shared union metadata inside its own
// jar — per-era packaging lint can't know the union contract, so it
// downgrades to warnings for this one artifact (all others stay strict)
tasks.matching { it.name == "remapNilJar" }.configureEach {
    (this as xyz.wagyourtail.unimined.remap.task.RemapJarTask)
        .jarLint.set(xyz.wagyourtail.unimined.api.spec.CheckLevel.WARN)
}

// Omnilook is a client-only mod — disable every server run
uniminedRuns.runs.configureEach {
    if (name.endsWith("Server")) enabled.set(false)
    // no FG2 prod overrides: the machinery knows runtime-deobf eras can't
    // consume merged artifacts (no nested jars, single input translation
    // namespace) — lexforge7/cleanroom ride their union-complete era jars
    // by default despite compose edges
    // no prod artifact override: the topology-aware default reads the
    // compose edges — neoforge/fabric/lexforge compose mojmap content
    // (no BaseMojmapImpl in their era jars) so they ride the chimera
    // union artifact; self-contained eras ride their own era jars
}

// quilt compiles the same slice as intermediaryfabric — same MC/mapping
// generation; only the loader differs
sourceSets.named("quilt") {
    java.srcDir("src/intermediaryfabric/java")
}

// ---------------------------------------------------------------------------
// dependencies
// ---------------------------------------------------------------------------

val ap: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    // shared main compiles against every loader API it dispatches to,
    // plus compile-only stubs for era machinery (src/stubs)
    compileOnly("org.spongepowered:mixin:${prop("mixin_version")}")
    compileOnly("org.ow2.asm:asm-tree:${prop("asm_version")}")
    compileOnly("net.fabricmc:fabric-loader:${prop("fabricloader_version")}")
    compileOnly(project.sourceSets.named("stubs").get().output)
    compileOnly("org.jetbrains:annotations:24.1.0")
    listOf("config", "config-impl", "utils").forEach {
        compileOnly("org.polyfrost.oneconfig:$it:${prop("oneconfig_version")}") { isTransitive = false }
    }

    ap("systems.manifold:manifold-exceptions:${prop("manifold_version")}")
    ap("systems.manifold:manifold-rt:${prop("manifold_version")}")


}

// NOTE: no compile hand-wire — era slices see shared main through the
// membership compile-stitching machinery (verified: forced recompiles of
// lexforge12/babric/neoforge/lexforge7/nil green with the wire removed)

// ---------------------------------------------------------------------------
// compilation: one union jar must load everywhere, so everything targets
// java 8 bytecode — compiled with a modern jdk
// ---------------------------------------------------------------------------

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xplugin:Manifold no-bootstrap", "-Xlint:-options"))
    options.annotationProcessorPath = options.annotationProcessorPath?.plus(ap) ?: ap
    options.release = 8
    javaCompiler = javaToolchains.compilerFor {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// ---------------------------------------------------------------------------
// resources: version/name expansion + the generated mixin platform index
// ---------------------------------------------------------------------------

val generatedResources = layout.buildDirectory.dir("generated/resources")

tasks.withType<ProcessResources> {
    filteringCharset = "UTF-8"
    val props = mapOf(
        "version" to project.version,
        "name" to prop("mod_name"),
        "description" to prop("mod_description"),
        "github" to prop("mod_github"),
    )
    inputs.properties(props)
    filesMatching(listOf("*.json", "mcmod.info", "META-INF/*.toml", "*.nilmod.css")) {
        expand(props)
    }
}

val generateMixinList by tasks.registering {
    val outputFile = generatedResources.map { it.dir("META-INF").file("mixinlist.properties") }
    val platformDirs = provider {
        uniminedMinecraft.environments.names.sorted().mapNotNull { envName ->
            val dir = file("src/$envName/java/dev/rdh/omnilook/mixin/$envName")
            if (dir.isDirectory) envName to dir else null
        }
    }
    inputs.files(platformDirs.map { it.map { (_, dir) -> dir } }).withPropertyName("mixinDirs")
    outputs.file(outputFile)
    doLast {
        val out = outputFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText(platformDirs.get().joinToString("\n") { (envName, dir) ->
            val classes = dir.listFiles()!!
                .filter { it.extension == "java" }
                .map { it.nameWithoutExtension }
                .sorted()
            "$envName=${classes.joinToString(",")}"
        })
    }
}

// upstream omnilook's ModMenuCompat is build-time ASM-generated (the class
// implements modmenu's API without a compile-time dependency on it, across
// both the legacy io.github.prospector and modern com.terraformersmc
// package variants) — generation logic lives in buildSrc, ported verbatim
val generateClasses by tasks.registering {
    val output = generatedResources.map { it.dir("dev/rdh/omnilook/config").file("ModMenuCompat.class") }
    outputs.file(output)
    doLast {
        generateModMenuCompat(generatedResources)
    }
}

tasks.processResources {
    dependsOn(generateMixinList)
    dependsOn(generateClasses)
    from(generatedResources)
}

// ---------------------------------------------------------------------------
// human verification: `runDevClients` launches every dev client in sequence
// ---------------------------------------------------------------------------

tasks.register("runDevClients") {
    group = "verification"
    description = "Launches every environment's dev client for human verification (close each game to advance; use --continue)."
    dependsOn(tasks.matching {
        it.name.matches(Regex("run[A-Z].*Client")) && !it.name.contains("Prod")
    })
}

