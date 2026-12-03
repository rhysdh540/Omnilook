@file:Suppress("UnstableApiUsage", "VulnerableLibrariesLocal")

import org.gradle.api.Action
import org.gradle.api.internal.artifacts.configurations.ResolutionBackedFileCollection
import org.gradle.api.attributes.java.TargetJvmVersion
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.taumc.gradle.compression.DeflateAlgorithm
import org.taumc.gradle.compression.JsonShrinkingType
import org.taumc.gradle.compression.entryprocessing.EntryProcessors
import org.taumc.gradle.compression.task.AdvzipTask
import org.taumc.gradle.compression.task.JarEntryModificationTask
import org.taumc.gradle.compression.util.toBytes
import xyz.wagyourtail.unimined.api.mapping.MappingBundle
import xyz.wagyourtail.unimined.api.mapping.SerializedMappingData
import xyz.wagyourtail.unimined.api.mapping.UmlMappingData
import xyz.wagyourtail.unimined.api.spec.CheckLevel
import xyz.wagyourtail.unimined.api.spec.Side
import xyz.wagyourtail.unimined.mapping.MappingTree
import xyz.wagyourtail.unimined.mapping.MappingsSpecImpl
import xyz.wagyourtail.unimined.mapping.Namespace
import xyz.wagyourtail.unimined.mapping.tree.graft
import xyz.wagyourtail.unimined.mapping.uniminedRepos
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.remap.RemapExtension
import xyz.wagyourtail.unimined.remap.RemapSurfaceSpec
import xyz.wagyourtail.unimined.remap.RemappedViewsSpec
import xyz.wagyourtail.unimined.remap.task.RemapJarTask
import xyz.wagyourtail.unimined.remap.ModArtifactsStepSpec
import xyz.wagyourtail.unimined.runs.RunConfig
plugins {
    id("idea")
    id("xyz.wagyourtail.unimined")
    id("org.taumc.gradle.compression")
}

group = "dev.rdh"
version = "mod_version"()
base.archivesName = project.name.lowercase()
// PASS-3 ADAPTATION: the foreign-stream `checks {}` DSL and even the interim
// `footgunChecks` property do not exist in clean upstream 5d43b0f8. There is
// no upstream opt-out to configure here; `main` remains narrowly pinned below.

//idea.module {
//    isDownloadSources = true
//    isDownloadJavadoc = true
//}

java.toolchain {
    languageVersion = JavaLanguageVersion.of(25)
}

val ap: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val mmstub: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val lexforge13MixinCarrier: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val repos = uniminedRepos()

repositories {
    exclusiveContent {
        forRepository {
            maven("https://repo.polyfrost.org/releases") {
                metadataSources { mavenPom(); artifact(); ignoreGradleMetadataRedirection() }
            }
        }
        filter { includeGroup("org.polyfrost.oneconfig") }
    }
    repos.modrinth.ensure()
    // jitpack serves com.github.LegacyModdingMC.UniMixins:unimixins-all-*
    // (fat jar — the modrinth build is modular without a deps pom)
    repos.jitpack.ensure()
    repos.fabric.ensure()
    repos.wagYourTail.ensure("releases")
    repos.sponge.ensure()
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
        forRepository { maven("https://libraries.minecraft.net") }
        filter { includeVersion("ca.weblite", "java-objc-bridge", "1.0.0") }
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

val SourceSetContainer.main by sourceSets.getting
val SourceSetContainer.stubs by sourceSets.creating

class PlatformsImpl(project: Project) : PlatformContainer<PlatformsImpl>(project) {
    val mojmap by creating {
        modSourceNamespaces.set(listOf("mojmap"))
    }

    val neoforge by creating {
        neoForge("neoforge_version"())
    }

    val fabric by creating {
        fabric("fabricloader_version"())
    }

    val intermediaryfabric by creating {
        fabric("fabricloader_version"())
    }

    val quilt by creating {
        quilt("quilt_loader_version"())
    }

    val legacyfabric by creating(feather) {
        legacyFabric("fabricloader_version"())
    }

    val ornithe by creating(Mappings { _, _, _ -> ornitheGenVersion = 2 } + feather) {
        ornitheMetadata()
        side.set(Side.CLIENT)
        ornitheFabric("fabricloader_version"())
    }

    val babric by creating(Mappings { _, _, _ -> nostalgia("babric_nostalgia_version"()) }) {
        // beta jars are split-era with disjoint obf namespaces — a merged
        // side forces a client+server jar merge that strict collision
        // policy rejects; the mod is client-only anyway (ornithe/liteloader
        // pin the same)
        side.set(Side.CLIENT)
        babric("babric_loader_version"())
    }

    val lexforge by forge()
    // Explicit product-id coverage: `lexforge` is the public selector for
    // the post-fork MinecraftForge line even though it resolves the same
    // net.minecraftforge:forge coordinate as `forge`. The era envs below
    // intentionally keep covering the `forge` descriptor; this one boots
    // the lexforge descriptor itself. Not part of the union-mod output —
    // it compiles the same modern-era slice purely as a runtime mirror.
    val lexforge21 by creating(include = false) {
        lexforge("lexforge21_version"())
    }
    val lexforge20 by forge()
    val lexforge16 by forge()
    val lexforge13 by forge(mappings = feather + featherForge112Fix) {
        // Entrypoint maps LexForge13 -> Forgelook16 — the multi-era
        // entrypoint class lives in the lexforge16 source set (union
        // mod: one source set per era, one jar). Its raw output is
        // mojmap 1.16.5 bytecode which can't execute on this env's
        // feather dev jar — feed the srg-bridged remap output
        // (lexforge16ToFeatherArtifact, below) instead. The shared modid
        // label merges it into this env's own MOD_CLASSES union — FML
        // groups the variable by label — so no second exploded mod (and
        // no second mods.toml) is made.
        mods {
            // TaskProvider — the dir must carry the extract task dep or
            // the run task consumes it as an undeclared input
            maybeCreate("omnilook").modFiles(extractLexforge16For13)
        }
    }
    val lexforge12 by forge(mappings = feather + featherForge112Fix)
    // Cleanroom is a Forge 1.12.2 fork continuation running the same
    // net.minecraftforge.fml LaunchWrapper era — the mixin plugin's
    // "LexForge12" platform detection matches it unchanged, so the mod
    // composition mirrors lexforge7: shared main + the lexforge12 era
    // source set ride in via the mods group (no src/cleanroom slice).
    // Unlike lexforge12 it needs no mixinbooter — cleanroom's userdev
    // libraries bundle sponge-mixin + mixinextras.
    val cleanroom by cleanroom(mappings = feather + featherForge112Fix) {
        mods {
            maybeCreate("omnilook").sourceSet("lexforge12")
        }
    }
    val lexforge7 by forge(mappings = feather + featherForge17Fix) {
        // the mixin plugin's "LexForge12" platform covers the whole
        // LaunchWrapper FML era (1.7.10 cpw.mods.fml + 1.8-1.12.2
        // net.minecraftforge.fml): Forgelook12 + the lexforge12 mixin
        // package run on 1.7.10 too — its fml imports are stubbed at
        // compile time and its static init catches the absence at
        // runtime. Not combineWith(): that composes the *environment*
        // (copies its transform section → 1.12.2's FMLTweaker + a
        // second classpath slice); this mod just spans two source
        // sets, so the output rides in via a MOD_CLASSES group.
        mods {
            maybeCreate("omnilook").sourceSet("lexforge12")
        }
        // srgRuntime stays off — it's an opt-in legacy-compat flag for
        // envs whose prod jar genuinely carries srg member names; this
        // env's chain (official→calamus→feather + stub searge overlay)
        // has no real srg column, so the dev jar runs feather-named
        // (1.x parity: deobf transformer stripped).

        // 1.7.10's version json declares tv.twitch:* for the in-game
        // streaming integration — Mojang pulled those artifacts from
        // libraries.minecraft.net and no mirror carries them; the
        // feature is dead, drop the deps (1.x same-era behavior)
        libraryFilter { it.group != "tv.twitch" }
    }

    val rift by creating(feather) {
        manifestUrls.add("https://skyrising.github.io/mc-versions/manifest/f/f/8444b7446a793191e0c496bba07ac41ff17031/1.13.2.json")

        rift("rift_minecraft_version"())

        // 1.x `minecraftRemapper.config { ignoreConflicts(true) }` — in 2.0
        // tiny-remap's ignoreConflicts is always on for the remap step
    }

    val liteloader by creating(searge + mcp) {
        side.set(Side.CLIENT)
        liteloader("liteloader_version"())
    }

    val nil by creating(feather) {
        side.set(Side.CLIENT)
        nil("nilloader_version"())
    }

    val bta by empty(include = false) { ss ->
        uniminedMinecraft.sourceSet(ss.name, Action<MinecraftEnvironment> {
            bta { }
            // PASS-2 ADAPTATION: combineWith(main) trips upstream's
            // un-disableable combination validation — resolving main's dev
            // namespace requires main's spec, and main is deliberately
            // versionless in this fixture (foreign `checks` DSL had an
            // opt-out; upstream 889904d6 has none). Replicated via the
            // mods-group channel like all creating()-based envs:
            mods {
                maybeCreate("omnilook").sourceSet("main")
            }
            version.set("bta_version"())
            side.set(Side.CLIENT)
            project.btaRuntime(this)
            // 1.x used the BTA fabric-loader fork — the `bta-babric`
            // descriptor is the only loader supporting `minecraft:bta`
            loader("bta-babric", "bta_loader_version"())
            // 1.x `runs.config("client") { javaVersion = VERSION_21 }` — 2.0
            // dropped per-run javaVersion; env-level covers the only run.
            javaVersion.set(21)
            eachRun(environmentId) {
                if (name == runName(environmentId, "server")) enabled.set(false)
                jvmArgs.add("-Dmixin.debug.export=true")
            }
        })
    }

    val reindev by empty { ss ->
        uniminedMinecraft.sourceSet(ss.name, Action<MinecraftEnvironment> {
            reindev { }
            // PASS-2 ADAPTATION: see bta above — reindev is skipped in pass 2.
            // combineWith(sourceSets.main)
            // Shared loader-agnostic code/resources still belong to the
            // launched mod even without environment composition.
            mods {
                maybeCreate("omnilook").sourceSet("main")
            }
            version.set("reindev_version"())
            side.set(Side.CLIENT)
            // Omnilook hand-maintains loader metadata fixture-wide; for
            // FoxLoader that metadata is manifest-shaped, so declare it
            // on the env's manifest-attribute channel rather than the
            // generated loader-document model.
            manifestAttributes.put("ModId", "omnilook")
            manifestAttributes.put("ModName", "mod_name"())
            manifestAttributes.put("ModVersion", project.version.toString())
            manifestAttributes.put("ModDesc", "mod_description"())
            manifestAttributes.put("ClientMod", "dev.rdh.omnilook.FoxlookMod")
            manifestAttributes.put("ClientMixin", "omnilook.mixins.json")
            eachRun(environmentId) {
                jvmArgs.add("-Dmixin.debug.export=true")
            }

            foxLoader("")
        })
    }
}

// PASS-2 ADAPTATION: upstream 889904d6 forge wiring reads `obfuscated`
// for every bound env in afterDslEval — including loaderless `main` —
// which resolves main's spec() and hard-fails on the deliberately
// missing version. main carries no net.minecraft references (shared
// loader-agnostic code compiled against stubs), so pinning a version is
// compile-safe; resolution stays on the vanilla pipeline (no loader).
uniminedMinecraft.sourceSet("main", Action<MinecraftEnvironment> {
    version.set("1.12.2")
    side.set(Side.CLIENT)
})

// 1.x had no implicit parent env — Omnilook's `main` is shared code
// compiled into two *different* MC versions (bta 8.0.1 / reindev
// 2.8.1_06) plus standalone envs that must not inherit `main`'s
// dependency buckets.
uniminedMinecraft.environments.configureEach {
    inheritParent.set(false)
    // Omnilook hand-maintains every loader descriptor in `main`'s
    // resources (1.x parity) — upstream 1f133b65 extraction added the
    // emitLoaderMetadata opt-out, so hand-maintained files stay
    // authoritative and no generated duplicates reach the classpath.
    emitLoaderMetadata.set(false)
}

// Union-mod cross-era bridge for the lexforge13 dev launch: prod jars
// run `src/lexforge16` code on 1.13.2 because the whole jar is remapped
// to the era's srg-named runtime; the dev jar runs feather-named, so the
// same slice must be remapped ad-hoc. No single mapping spans the
// version gap — the two envs' trees meet at `searge` (srg member ids are
// version-stable: `func_195049_a` on 1.16.5's Entity.turn is the same id
// on 1.13.2's EntityPlayerSP). Classes whose mcp names differ between
// versions (ClientPlayerEntity↔EntityPlayerSP) don't bridge — the
// entrypoint Forgelook16 avoids them; `lexforge16.MouseHandlerMixin` is
// additionally vetoed by MixinPlugin on dev (feather `Entity` has no
// `turn` — the srg ids disagree on which class declares it).
// `lexforge16Jar` registers inside `platforms` init below — too late
// for the `mods {}` action to see the chain's output, so jar the
// source-set output directly
val lexforge16UnionJar by tasks.registering(Jar::class) {
    from(sourceSets.maybeCreate("lexforge16").output)
    destinationDirectory.set(layout.buildDirectory.dir("remapped"))
    archiveFileName.set("lexforge16-mojmap.jar")
}
// one-hop equivalent of `mojmap(1.16.5) -> searge -> feather(1.13.2)`:
// graft the two env trees on their shared `searge` column — the
// `MigrateMappingsTask` mechanism (`MappingTree.graft`) — into a
// direct mojmap->feather tree, then a single remap pass. Rows whose
// srg key doesn't bridge versions (renamed classes like
// ClientPlayerEntity/EntityPlayerSP, 1.16-only members) degrade to
// mojmap identity instead of dangling srg names
val lexforge16ToFeatherBundle = layout.buildDirectory.file("remapped/lexforge16-mojmap-to-feather.bundle")
val lexforge16MojmapSrgBundle = uniminedMinecraft.mappingBundle("lexforge16", "mojmap", "searge")
val lexforge13SrgFeatherBundle = uniminedMinecraft.mappingBundle("lexforge13", "searge", "feather")
val graftLexforge16ToFeather by tasks.registering {
    inputs.files(lexforge16MojmapSrgBundle, lexforge13SrgFeatherBundle)
    outputs.file(lexforge16ToFeatherBundle)
    doLast {
        val t16 = SerializedMappingData.readEither(lexforge16MojmapSrgBundle.get().asFile.toPath())
            .view(MappingTree::class.java) ?: error("lexforge16 bundle has no MappingTree view")
        val t13 = SerializedMappingData.readEither(lexforge13SrgFeatherBundle.get().asFile.toPath())
            .view(MappingTree::class.java) ?: error("lexforge13 bundle has no MappingTree view")
        val grafted = t16.graft(t13, Namespace("searge"), Namespace("mojmap"), Namespace("feather"))
        // graft copies class metadata verbatim — inner-class name maps
        // and ns-bound elements reference *every* source-tree column
        // (official/searge/mojmap), while the grafted tree declares
        // only [mojmap, feather]; UMFB serialization requires every
        // referenced ns in the header, so adopt the source namespaces
        // (existing ones are skipped by addNamespaces)
        grafted.addNamespaces(t16.namespaces.toList())
        val out = lexforge16ToFeatherBundle.get().asFile.toPath()
        if (SerializedMappingData.write(UmlMappingData(grafted), out).isEmpty()) {
            MappingBundle.capture("mojmap", "feather", grafted).write(out)
        }
    }
}
val lexforge16ToFeatherArtifact = uniminedRemap.artifact("Lexforge16ToFeather") {
    input.set(lexforge16UnionJar.flatMap { it.archiveFile })
    mappings.set(graftLexforge16ToFeather.map { lexforge16ToFeatherBundle.get() })
    from.set("mojmap")
    to.set("feather")
    classpath.from(
        provider { configurations.named("lexforge16MinecraftDev").get() },
        provider { configurations.named("lexforge13MinecraftDev").get() },
    )
}

// FML's MOD_CLASSES entries are exploded dirs — unpack the result
val lexforge16For13Dir = layout.buildDirectory.dir("remapped/lexforge16-for-lexforge13")
val extractLexforge16For13 by tasks.registering(Sync::class) {
    from(zipTree(lexforge16ToFeatherArtifact.flatMap { it.outputArtifact }))
    into(lexforge16For13Dir)
}

val platforms = PlatformsImpl(project)

// Quilt targets the same Minecraft/mapping generation as intermediaryfabric;
// compile the same slice into a second loader-specific environment rather
// than copying sources (the runtime mixin platform remains IntermediaryFabric).
platforms.quilt.sourceSet.java.srcDir("src/intermediaryfabric/java")

// Same Minecraft/mapping generation as lexforge; compiling the slice into
// the mirror env gives FML a non-empty env mod root to discover.
platforms.lexforge21.sourceSet.java.srcDir("src/lexforge/java")

// Native Quilt metadata is exercised only in dev. Production keeps the
// hand-maintained fabric.mod.json compatibility path above: Quilt scans both
// formats when both are visible, so the dev mod roots are filtered copies of
// main's output with FMJ removed and quilt.mod.json added. These copies are
// deliberately not in src/*/resources, keeping the dev-only QMJ out of jars.
// Classes and resources stay as two roots because fabric-family classpath
// groups model exploded mods that way; Quilt ignores single-entry groups as
// having no effect and then warns that the mod is outside the mods block.
val prepareQuiltDevModClasses by tasks.registering(Sync::class) {
    from(sourceSets.main.output.classesDirs)
    // the loader-specific half of the same logical mod — platform
    // implementation classes and env-specific mixins live outside main
    from(platforms.quilt.sourceSet.output.classesDirs)
    into(layout.buildDirectory.dir("quiltDevModRoot/classes"))
}

val prepareQuiltDevModResources by tasks.registering(Sync::class) {
    dependsOn(
        sourceSets.main.processResourcesTaskName,
        platforms.quilt.sourceSet.processResourcesTaskName,
    )
    from(requireNotNull(sourceSets.main.output.resourcesDir)) {
        exclude("fabric.mod.json")
    }
    from(requireNotNull(platforms.quilt.sourceSet.output.resourcesDir))
    from("src/quilt/metadata") {
        filesMatching("*.json") {
            expand(
                "version" to project.version,
                "name" to "mod_name"(),
                "description" to "mod_description"(),
                "github" to "mod_github"(),
            )
        }
    }
    into(layout.buildDirectory.dir("quiltDevModRoot/resources"))
    // Shared authored resources are the mod metadata; env-generated artifact
    // manifests must not overwrite them, but unique quilt resources still copy.
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val prepareQuiltDevModRoot by tasks.registering {
    dependsOn(prepareQuiltDevModClasses, prepareQuiltDevModResources)
}

val quiltDevModFiles = files(
    layout.buildDirectory.dir("quiltDevModRoot/classes"),
    layout.buildDirectory.dir("quiltDevModRoot/resources"),
)
quiltDevModFiles.builtBy(prepareQuiltDevModClasses, prepareQuiltDevModResources)

val mainSourceSet = sourceSets.main
platforms.quilt.minecraft.mods.named("omnilook") {
    check(sourceSets.remove(mainSourceSet)) {
        "quilt dev mod root replacement must detach the shared main source set"
    }
    modFiles(quiltDevModFiles)
}

listOf(platforms.bta.sourceSet.compileClasspathConfigurationName, platforms.bta.sourceSet.runtimeClasspathConfigurationName).forEach {
    configurations.named(it) { attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17) }
}

(sourceSets - sourceSets.main).forEach {
    tasks.named(it.classesTaskName) {
        group = "platform"
    }

    tasks.findByName(it.jarTaskName)?.apply {
        group = "platform"
    }
}

dependencies {
    compileOnly("org.spongepowered:mixin:${"mixin_version"()}")
    compileOnly("org.ow2.asm:asm-tree:${"asm_version"()}")
    compileOnly("net.fabricmc:fabric-loader:${"fabricloader_version"()}")
    compileOnly(sourceSets.stubs.output)
    compileOnly("org.jetbrains:annotations:24.1.0")
    listOf("config", "config-impl", "utils").forEach {
        compileOnly("org.polyfrost.oneconfig:$it:${"oneconfig_version"()}") { isTransitive = false }
    }

    ap("systems.manifold:manifold-exceptions:${"manifold_version"()}")
    ap("systems.manifold:manifold-rt:${"manifold_version"()}")

    platforms {
        forEach {
            it.sourceSet.compileClasspath += sourceSets.main.output
        }
        // 1.x `fabricApi.legacyFabricModule(module, apiVersion)` resolved
        // the module's own version from the bundle POM — for
        // legacy-fabric-api 1.12.0+1.12.2 that's 1.1.1+886a9446331c
        legacyfabric.modImplementation(
            "net.legacyfabric.legacy-fabric-api:legacy-fabric-keybindings-api-v1-common:1.1.1+886a9446331c"
        )

        ornithe.modImplementation("net.ornithemc.osl-gen2:core:0.11.0+mc14w27a-mc1.14.4")
        ornithe.modImplementation("net.ornithemc.osl-gen2:keybinds:0.3.0+mc17w16a-mc1.12.2")

        fabric.implementation(platforms.mojmap.dep)

        intermediaryfabric.modImplementation("dev.isxander:yet-another-config-lib:3.8.1+1.21.11-fabric")
        intermediaryfabric.modImplementation("me.shedaniel.cloth:cloth-config-fabric:15.0.140")
        intermediaryfabric.modImplementation("com.terraformersmc:modmenu:17.0.1")
        // Unimined cannot statically remap the new Mixin API's array-valued @At.
        intermediaryfabric.compileOnly("org.spongepowered:mixin:${"mixin_version"()}")
        intermediaryfabric.sourceSet.compileClasspath = intermediaryfabric.sourceSet.compileClasspath.filter {
            !it.name.startsWith("sponge-mixin-")
        }
        mmstub(intermediaryfabric.implementation("dev.rdh:modmenu-legacy-compat-stub:1.0")!!)

        quilt.modImplementation("dev.isxander:yet-another-config-lib:3.8.1+1.21.11-fabric")
        quilt.modImplementation("me.shedaniel.cloth:cloth-config-fabric:15.0.140")
        quilt.modImplementation("com.terraformersmc:modmenu:17.0.1")
        // Same mixin-remap constraint as the mirrored intermediaryfabric slice.
        quilt.compileOnly("org.spongepowered:mixin:${"mixin_version"()}")
        quilt.sourceSet.compileClasspath = quilt.sourceSet.compileClasspath.filter {
            !it.name.startsWith("sponge-mixin-")
        }
        quilt.implementation("dev.rdh:modmenu-legacy-compat-stub:1.0")

        neoforge.modImplementation("dev.isxander:yet-another-config-lib:3.6.1+1.21-neoforge") {
            exclude("thedarkcolour", "kotlinforforge-neoforge")
        }
        neoforge.modImplementation("me.shedaniel.cloth:cloth-config-neoforge:15.0.140")
        neoforge.implementation(platforms.mojmap.dep)

        lexforge.implementation(platforms.mojmap.dep)
        lexforge21.implementation(platforms.mojmap.dep)

        lexforge20.modImplementation("me.shedaniel.cloth:cloth-config-forge:11.1.136")

        lexforge16.modImplementation("me.shedaniel.cloth:cloth-config-forge:4.17.132")

        lexforge7.modRuntimeOnly("com.github.LegacyModdingMC.UniMixins:unimixins-all-1.7.10:0.1.14")

        lexforge12.modRuntimeOnly("maven.modrinth:mixinbooter:6jJK1B2d")

        // modernmixins must reach `gameDir/mods`, not -cp: FML's
        // ModDirTransformerDiscoverer loads service jars in a dedicated
        // TransformerClassLoader — its MixinsClassLoader reparent then
        // works as designed; on -cp that reparent self-loops
        // (CLASS_LOADER == TransformingClassLoader.parent).
        // `modFolderFiles` stages the raw jar into runDir/mods —
        // never on the launch classpath.
        lexforge13MixinCarrier("maven.modrinth:modernmixins:rVn7ZhuV")
        // PASS-2 ADAPTATION: modFolderFiles is foreign-stream only (absent
        // upstream 889904d6); lexforge13 is skipped in pass 2 regardless.
        // uniminedRuns.runs.named("lexforge13Client", Action<RunConfig> {
        //     modFolderFiles.from(lexforge13MixinCarrier)
        // })

        lexforge12.compileOnly("org.spongepowered:mixin:${"mixin_version"()}")
        lexforge12.compileOnly("org.ow2.asm:asm-tree:${"asm_version"()}")
        lexforge12.compileOnly("io.github.llamalad7:mixinextras-common:0.5.0-rc.1")

        lexforge13.compileOnly("org.spongepowered:mixin:${"mixin_version"()}")
        lexforge13.compileOnly("org.ow2.asm:asm-tree:${"asm_version"()}")
        lexforge13.compileOnly("io.github.llamalad7:mixinextras-common:0.3.6")

        rift.compileOnly(sourceSets.stubs.output)

        // nilloader lands via the `nil()` env verb — modImplementation
        // (compile classpath) + nilAgent (-javaagent)

        // reindev might be a little broken
        reindev.implementation("org.semver4j:semver4j:5.3.0")
        reindev.implementation("net.fabricmc:sponge-mixin:0.15.0+mixin.0.8.7")
        reindev.implementation("io.github.llamalad7:mixinextras-common:0.4.0")
        reindev.implementation("org.apache.commons:commons-lang3:3.3.2")
    }
}

// intellij auto-download/find sources
gradle.taskGraph.whenReady {
    allTasks.filter { it.name.startsWith("ijDownloadArtifact") && it.javaClass.name.startsWith("IjDownloadTask") }.forEach { task ->
        // https://github.com/JetBrains/intellij-community/blob/00c6a47ee4f5aa01215d7bbdf9a07d5f30e8ab0f/plugins/gradle/tooling-extension-impl/resources/org/jetbrains/plugins/gradle/tooling/internal/init/downloadArtifact.gradle#L19
        @Suppress("UNCHECKED_CAST")
        val property = task.javaClass.getMethod("getCollectionProvider").invoke(task) as Property<FileCollection>
        val path = property.get() as ResolutionBackedFileCollection

        val name = path.resolutionHost.displayName.removePrefix("configuration ':").removeSuffix("'")
        val configuration = configurations.find { it.name == name } ?: error("no configuration $name")

        val dep = configuration.incoming.dependencies.singleOrNull() ?: return@forEach

        fun Dependency.isGameDep(): Boolean {
            if (this.group == "net.minecraft" && this.name.startsWith("minecraft+")) return true
            if (this.group == "net.silveros" && this.name.startsWith("reindev+")) return true
            return false
        }

        // run genSources for minecraft — 2.x `gen<Env>Sources` has no
        // programmatic `run()` entry point; it resolves through the
        // normal task pipeline when IntelliJ requests sources.
        if (dep.isGameDep()) {
            val sourceSetName = dep.name.substringAfter("+")
            val sourceSet = sourceSets.findByName(sourceSetName) ?: error("no source set $sourceSetName")
            tasks.getByName(envTaskName("gen", sourceSet.name, "Sources"))
        }

        // for remapped dependencies, disable the task (nothing to do for now)
        if (dep.group?.startsWith("remapped_") == true) {
            task.enabled = false
        }
    }
}

tasks.withType<AbstractArchiveTask> {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    includeEmptyDirs = false

    destinationDirectory = layout.buildDirectory.dir("devlibs")
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xplugin:Manifold no-bootstrap", "-Xlint:-options"))
    options.annotationProcessorPath = options.annotationProcessorPath?.plus(ap) ?: ap
    options.release = 8
    javaCompiler = javaToolchains.compilerFor {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

val generatedOutput = layout.buildDirectory.dir("generated/resources")

val generateClasses by tasks.registering {
    doLast {
        generateModMenuCompat(generatedOutput)
    }
}

tasks.withType<ProcessResources> {
    filteringCharset = "UTF-8"

    val props = mapOf(
        "version" to project.version,
        "name" to "mod_name"(),
        "description" to "mod_description"(),
        "github" to "mod_github"(),
    )

    inputs.properties(props)

    filesMatching(listOf("*.json", "mcmod.info", "META-INF/*.toml", "*.nilmod.css")) {
        expand(props)
    }
}

val generateMixinList by tasks.registering(GenerateMixinList::class) {
    group = "build"
    outputs.upToDateWhen { false }

    outputFile = generatedOutput.map { it.dir("META-INF").file("mixinlist.properties") }
}

tasks.processResources {
    dependsOn(generateMixinList)
    dependsOn(generateClasses)
    from(generatedOutput)
}

val mergeJijs by tasks.registering(Jar::class) {
    group = "build"
    archiveClassifier = "jij"
    manifest.attributes("Calamus-Generation" to "2")

    from(mmstub) {
        into("META-INF/")
        rename { "mm.jar" }
    }

    // put a string into a path
    from(temporaryDir.resolve("m.json")) {
        rename { "fabric.mod.json" }
    }

    doFirst {
        temporaryDir.resolve("m.json").writeText(
            """
            {
              "schemaVersion": 1,
              "id": "omnilook-inner",
              "version": "$version",

              "custom": {
                "modmenu": {
                  "parent": {
                    "id": "omnilook"
                  }
                }
              },

              "jars": [
                { "file": "META-INF/mm.jar" }
              ]
            }
        """.trimIndent())
    }

    destinationDirectory = layout.buildDirectory.dir("devlibs")
}

val jarEntryModificationAction = Action<JarEntryModificationTask> {
    group = "build"
    archiveClassifier = ""

    json(JsonShrinkingType.MINIFY) { it.endsWith(".json") || it.endsWith(".mcmeta") || it == "mcmod.info" }
    process(EntryProcessors.minifyClass())
    process { name, bytes ->
        if (!name.endsWith(".class")) return@process bytes

        val cn = ClassNode().also {
            ClassReader(bytes).accept(it, ClassReader.SKIP_DEBUG)
        }

        cn.signature = null
        cn.methods.forEach { it.signature = null }
        cn.fields.forEach { it.signature = null }

        if (cn.invisibleAnnotations?.any { it.desc == "Lorg/spongepowered/asm/mixin/Mixin;" } == true) {
            cn.methods.removeAll { it.name == "<init>" && it.instructions.size() <= 3 }

            cn.fields.removeAll {
                it.visibleAnnotations?.any { it.desc == "Lorg/spongepowered/asm/mixin/Shadow;" } == true && it.visibleAnnotations.size == 1
            }

            cn.methods.removeAll {
                it.visibleAnnotations?.any { it.desc == "Lorg/spongepowered/asm/mixin/Shadow;" } == true && it.visibleAnnotations.size == 1
            }
        }

        cn.toBytes()
    }

    // TODO: make this more robust
    process { name, bytes ->
        if (!name.endsWith(".toml")) return@process bytes
        return@process String(bytes).lineSequence()
            .filterNot { it.isBlank() } // remove blank lines
            .map { it.substringBefore('#') } // remove comments
            .map { it.trim() } // remove leading and trailing whitespaces
            .map { it.replace(Regex("\\s*=\\s*"), "=") } // remove whitespaces around '='
            .joinToString("\n").toByteArray()
    }
}

val compressJij = tau.compression.compress<JarEntryModificationTask>(mergeJijs, replaceOriginal = true) {
    entryCompression = ZipEntryCompression.STORED
    jarEntryModificationAction(this)
}

// region mergeJars and compression
val mergeJars by tasks.registering(Jar::class) {
    group = "build"
    archiveClassifier = "dev"
    from(sourceSets.main.output)
    from(platforms.reindev.sourceSet.output)
    from(platforms.bta.sourceSet.output)

    destinationDirectory = layout.buildDirectory.dir("libs")

    from(file("LICENSE")) {
        into("META-INF")
    }

    mustRunAfter("jar")

    from(compressJij) {
        into("META-INF")
        rename { "ji.jar" }
    }

    manifest.attributes(
        "MixinConfigs" to "omnilook.mixins.json",
        "Calamus-Generation" to "2",
        "Fabric-Loom-Mixin-Remap-Type" to "static",

        // old forge stuff
        "FMLCorePlugin" to "dev.rdh.omnilook.MixinPlugin",
        "FMLCorePluginContainsFMLMod" to true,
        "ForceLoadAsMod" to true,
        "TweakClass" to "org.spongepowered.asm.launch.MixinTweaker",

        // reindev stuff
        "ModId" to "omnilook",
        "ModName" to "mod_name"(),
        "ModVersion" to project.version,
        "ModDesc" to "mod_description"(),
        "ClientMod" to "dev.rdh.omnilook.FoxlookMod",
        "ClientMixin" to "omnilook.mixins.json",
    )
}

val fabricLoaderIds = setOf("fabric", "quilt", "legacyfabric", "babric", "ornithe", "bta-babric")

val Platform.isFabric
    get() = this.minecraft.loaderSpec.orNull?.name in fabricLoaderIds

afterEvaluate {
    // Omnilook is one union mod: shared `main` resources intentionally
    // carry metadata for every loader, and nil is the one loader whose
    // discovery model requires that shared output inside this env jar.
    // Per-era production lint cannot know that union-mod contract, so
    // downgrade it for this artifact only; other loaders remain strict.
    tasks.named("remapNilJar", RemapJarTask::class) {
        jarLint.set(CheckLevel.WARN)
    }
    mergeJijs.configure {
        platforms.filter { it.includeInOutput && it.isFabric }.forEach {
            from(zipTree(it.outputJar.archiveFile))
        }
    }
    mergeJars.configure {
        platforms.filter { it.includeInOutput && !it.isFabric }.forEach {
            from(zipTree(it.outputJar.archiveFile))
        }
    }
}

val compressJar1 = tau.compression.compress<JarEntryModificationTask>(mergeJars, replaceOriginal = false) {
    jarEntryModificationAction(this)
}

val compressJar2 = tau.compression.compress<AdvzipTask>(compressJar1) {
    level = DeflateAlgorithm.INSANE
}

tasks.assemble {
    dependsOn(mergeJars, compressJar2)
}

val smokeLoader = providers.gradleProperty("smokeLoader").getOrElse("fabric").lowercase()
val smokeMinecraftVersion = providers.gradleProperty("smokeMinecraftVersion").getOrElse(when (smokeLoader) {
    "babric" -> "babric_minecraft_version"()
    "rift" -> "rift_minecraft_version"()
    "ornithe", "legacyfabric", "liteloader", "cleanroom" -> "1.12.2"
    "nil" -> "nil_minecraft_version"()
    "foxloader" -> "reindev_version"()
    "bta" -> "bta_version"()
    else -> "1.21.1"
})
val smokeLoaderVersion = providers.gradleProperty("smokeLoaderVersion").orNull ?: when (smokeLoader) {
    "fabric", "ornithe", "legacyfabric" -> "fabricloader_version"()
    "babric" -> "babric_loader_version"()
    "bta" -> "bta_loader_version"()
    "rift" -> smokeMinecraftVersion
    "liteloader" -> "liteloader_version"()
    "nil" -> "nilloader_version"()
    "quilt" -> "0.30.1"
    "forge" -> platforms.firstOrNull { it.name.startsWith("lexforge") && it.minecraft.version.get() == smokeMinecraftVersion }
        ?.let { "${smokeMinecraftVersion}-${prop("${it.name}_version")}" }
        ?: error("Set -PsmokeLoaderVersion to the full Forge version for $smokeMinecraftVersion")
    "neoforge" -> if (smokeMinecraftVersion == "neoforge_minecraft_version"()) "21.1.${"neoforge_version"()}"
        else error("Set -PsmokeLoaderVersion to the full NeoForge version for $smokeMinecraftVersion")
    "cleanroom" -> "cleanroom_version"()
    "foxloader" -> null
    else -> error("Unknown smokeLoader: $smokeLoader")
}
val requiredSmokeMods = when (smokeLoader) {
    "ornithe" -> if (smokeMinecraftVersion.startsWith("in-") || smokeMinecraftVersion.startsWith("inf-")) emptyList()
        else listOf("maven.modrinth:osl:${"ornithe_stdlib_version"()}")
    "forge" if smokeMinecraftVersion == "1.7.10" -> listOf("maven.modrinth:unimixins:SeOh2lEZ")
    "forge" if smokeMinecraftVersion.compareFlexVer("1.13") < 0 -> listOf("maven.modrinth:mixinbooter:6jJK1B2d")
    "forge" if smokeMinecraftVersion.compareFlexVer("1.14") < 0 -> listOf("maven.modrinth:modernmixins:rVn7ZhuV")
    "forge" if smokeMinecraftVersion.compareFlexVer("1.15.2") < 0 -> listOf("maven.modrinth:mixinbootstrap:hOGSWOX8")
    in listOf("fabric", "legacyfabric") if smokeMinecraftVersion == "1.6.4" -> listOf("maven.modrinth:legacy-fabric-api:E9wI3ZXg")
    else -> emptyList()
}
val ornitheModMenuVersions = setOf(
    "b1.7.3", "b1.8.1", "1.0.0", "1.1", "1.2.5", "1.3.2", "1.4.7", "1.5.2", "1.6.4",
    "1.7.7", "1.7.9", "1.7.10", "1.8.1", "1.8.8", "1.8.9", "1.9.4", "1.10.2", "1.11.2", "1.12.2", "1.13.2"
)
val smokeMods = requiredSmokeMods + (providers.gradleProperty("smokeMods").orNull?.split(',') ?: if (
    smokeLoader == "fabric" && smokeMinecraftVersion == "1.21.1"
) listOf(
    "net.fabricmc.fabric-api:fabric-api:0.102.1+1.21.1",
    "me.shedaniel.cloth:cloth-config-fabric:15.0.140:fabric",
    "com.terraformersmc:modmenu:11.0.3"
) else if (smokeLoader == "bta") listOf(
    "turniplabs:modmenu-bta:5.0.2"
) else if (smokeLoader == "ornithe" && smokeMinecraftVersion in ornitheModMenuVersions) listOf(
    "com.terraformersmc:modmenu:0.5.0+mc$smokeMinecraftVersion"
) else emptyList()).filter { it.isNotBlank() }.map { it.trim() }
val smokeJar = providers.gradleProperty("smokeJar").orNull?.let { file(it) } ?: compressJar2
val smokeTest = runProduction("smokeTest", smokeJar, smokeLoader, smokeMods, when (smokeLoader) {
    "forge" -> "net.minecraftforge:forge:$smokeLoaderVersion:installer"
    "neoforge" -> "net.neoforged:neoforge:$smokeLoaderVersion:installer"
    "cleanroom" -> "com.cleanroommc:cleanroom:$smokeLoaderVersion:installer"
    else -> null
}) {
    version.set(smokeMinecraftVersion)
    when (smokeLoader) {
        "fabric" -> if (version.get().compareFlexVer("1.13") < 0) legacyFabric(smokeLoaderVersion!!)
            else fabric(smokeLoaderVersion!!)
        "ornithe" -> {
            ornitheMetadata()
            mappings(Action<MappingsSpecImpl> { ornitheGenVersion = 2 })
            ornitheFabric(smokeLoaderVersion!!)
            uniminedRuns.runs.named(runName(environmentId, "client"), Action<RunConfig> {
                systemProperties.put("fabric.gameVersion", version.get())
                systemProperties.put("fabric.fixPackageAccess", "true")
            })
        }
        "legacyfabric" -> legacyFabric(smokeLoaderVersion!!)
        "babric" -> babric(smokeLoaderVersion!!)
        "bta" -> legacyFabric(smokeLoaderVersion!!)
        "quilt" -> quilt(smokeLoaderVersion!!)
        "rift" -> {
            manifestUrls.add("https://skyrising.github.io/mc-versions/manifest/f/f/8444b7446a793191e0c496bba07ac41ff17031/1.13.2.json")
            rift(smokeLoaderVersion!!)
            // 1.x `minecraftRemapper.config { ignoreConflicts(true) }` — always on in 2.0
        }
        "liteloader" -> {
            mappings(Action<MappingsSpecImpl> { searge() })
            liteloader(smokeLoaderVersion!!)
            // 1.x `mods { modImplementation { namespace("searge") { mixinRemap {...} } } }`
            // — the mixinRemap reset knobs have no 2.0 equivalent; the
            // searge-namespace dep remap is the part that carries over.
            uniminedRemap.remappedViewsFor(environmentId, "modImplementation", Action<RemappedViewsSpec> {
                namespace("searge")
            })
        }
        "forge" -> repos.minecraftForge.ensure()
        "neoforge" -> repos.neoForged.ensure()
        // loader never applies to the smoke env — production forges run
        // off the installer-built version json; cleanroom's maven repos
        // arrive with the forge transform plugin's descriptor repos
        "cleanroom" -> Unit
        "foxloader" -> {
            if (smokeLoaderVersion == null) foxLoader("") else foxLoader(smokeLoaderVersion)
        }
        "nil" -> nil(smokeLoaderVersion!!)
        else -> error("Unknown smokeLoader: $smokeLoader")
    }
}

dependencies {
    val runtimeOnly = smokeTest.sourceSet.runtimeOnlyConfigurationName
    if (uniminedMinecraft.environments.getByName(smokeTest.sourceSet.name).obfuscated.get()) when (smokeLoader) {
        "fabric", "quilt" -> add(runtimeOnly, if (smokeMinecraftVersion.compareFlexVer("1.13") < 0)
            "net.legacyfabric:intermediary:$smokeMinecraftVersion:v2" else "net.fabricmc:intermediary:$smokeMinecraftVersion")
        "ornithe" -> add(runtimeOnly, "net.ornithemc:calamus-intermediary-gen2:$smokeMinecraftVersion:v2")
        "legacyfabric" -> add(runtimeOnly, "net.legacyfabric:intermediary:$smokeMinecraftVersion:v2")
        "babric" -> add(runtimeOnly, "babric:intermediary:$smokeMinecraftVersion")
    }
}

// endregion

// 1.x `tasks.withType<RemapJarTask> { mixinRemap { disableRefmap();
// enableMixinExtra() } }` — 2.0's mod-artifacts step on each env's jar surface.
// PASS-3 ADAPTATION: upstream 5d43b0f8 only inserts the implicit namespace
// `remap` core when a jar surface has *no* declared steps; declaring
// modArtifacts here therefore accidentally removes Minecraft's core remap and
// every env compiles against obfuscated classes. The foreign stream pass-1
// semantics (and upstream's own later local correction) are that enhancement
// steps augment the core remap, so declare it explicitly before modArtifacts.
platforms.forEach { platform ->
    uniminedRemap.jar(platform.sourceSet.name, Action<RemapSurfaceSpec> {
        remap()
        modArtifacts(action = Action<ModArtifactsStepSpec> {
            disableRefmap()
            enableMixinExtra()
        })
    })
}
uniminedRemap.jar(smokeTest.sourceSet.name, Action<RemapSurfaceSpec> {
    remap()
    modArtifacts(action = Action<ModArtifactsStepSpec> {
        disableRefmap()
        enableMixinExtra()
    })
})

// 1.x `foxLoader { modId = "omnilook" }` — the loader's `{modid}` launch arg
// resolves from `mod.id` in 2.0 (project.name "omnilook" would also match).
uniminedMod.id.set("omnilook")

operator fun String.invoke() = prop(this)

tasks.register("dbgObf") {
    doLast {
        val env = uniminedMinecraft.sourceSet("intermediaryfabric")
        println("OBF=" + env.obfuscated.get())
        println("DEVNS=" + env.devNamespace.orNull)
        println("DEVNS-EXT=" + uniminedMinecraft.devNamespace("intermediaryfabric").orNull)
        println("MODSRC=" + env.modSourceNamespaces.orNull)
    }
}

tasks.register("dbgLoader") {
    doLast {
        val env = uniminedMinecraft.sourceSet("intermediaryfabric")
        println("LOADERSPEC=" + env.loaderSpec.orNull)
        println("LOADERNAME=" + env.loaderSpec.orNull?.name)
    }
}

tasks.register("dbgSteps") {
    doLast {
        val remap = project.extensions.getByType<xyz.wagyourtail.unimined.remap.RemapExtension>()
        val steps = remap.dependencyPipelineSteps("intermediaryfabric", xyz.wagyourtail.unimined.remap.spi.RemapSurface.JAR).get()
        steps.forEach { s ->
            print("STEP " + s.javaClass.simpleName)
            if (s is xyz.wagyourtail.unimined.remap.AccessRemapStepSpec) {
                print(" labels=" + s.namespaceLabels + " devLabel=" + s.devNamespaceLabel + " aliases=" + s.namespaceAliases + " devAliases=" + s.devNamespaceAliases)
            }
            if (s is xyz.wagyourtail.unimined.remap.ModArtifactsStepSpec) {
                print(" emitRefmap=" + s.emitRefmap + " mixinRemapOff=" + s.mixinRemapOff + " force=" + s.forceMixinTables + " noRefmap=" + s.noRefmapConfigs)
            }
            println()
        }
    }
}

tasks.register("dbgContrib") {
    doLast {
        val remap = project.extensions.getByType<xyz.wagyourtail.unimined.remap.RemapExtension>()
        val envSpec = remap.sourceSet("intermediaryfabric")
        val surf = envSpec.configuredSurfaces()[xyz.wagyourtail.unimined.remap.spi.RemapSurface.JAR]
        println("DECLARED=" + (surf?.let { it.steps.map { s -> s.javaClass.simpleName } }))
        println("CONTRIB:")
        surf?.contributed?.forEach { s ->
            println("  " + s.javaClass.name + " scope=" + surf.contributedScopes[s] +
                (if (s is xyz.wagyourtail.unimined.remap.AccessRemapStepSpec) " labels=" + s.namespaceLabels else ""))
        }
    }
}

// Human-verification aggregates — `runDevClients` launches every
// env's dev client back-to-back (close each game to advance);
// `runProdClients` does the same against the production-remapped
// mod jars. Task-name matching stays lazy: run tasks only exist
// once unimined's post-DSL wiring realizes them, and the collection
// isn't read until task-graph resolution.
tasks.register("runDevClients") {
    group = "verification"
    description = "Launches every environment's dev client sequentially for human verification (close each game to advance; use --continue to survive a crashed launch)."
    dependsOn(tasks.matching {
        it.name.matches(Regex("run[A-Z].*Client")) && !it.name.contains("Prod")
    })
}

// The fixture's production testing is property-parameterized
// (`runProduction` in buildSrc): one `smokeTest` env per invocation,
// selected with -PsmokeLoader=<loader> [-PsmokeMinecraftVersion=v].
// Its `beforeRun` hook stages the built mod jar into the run dir's
// `mods/` folder (renamed `omnilook.jar`/`omnilook.litemod`, with
// stale-file cleanup). This task is the convenient entry point:
// builds the production jar chain up front so remap/compression
// failures surface before the launch, then runs the prod client.
// Matrix usage: `./gradlew runProdClients -PsmokeLoader=fabric`,
// then `-PsmokeLoader=forge`, etc. (one loader per invocation).
tasks.register("runProdClients") {
    group = "verification"
    description = "Builds the production mod jar and launches the smoke-test prod client for -PsmokeLoader=<loader> (default fabric)."
    dependsOn(compressJar2)
    dependsOn(tasks.matching {
        it.name.matches(Regex("run[A-Z].*ProdClient"))
    })
}

