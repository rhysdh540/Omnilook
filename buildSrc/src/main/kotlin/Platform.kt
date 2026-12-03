import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.internal.file.UnionFileCollection
import org.gradle.api.tasks.SourceSet
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.get
import xyz.wagyourtail.commonskt.utils.capitalized
import xyz.wagyourtail.unimined.UniminedExtension
import xyz.wagyourtail.unimined.mapping.MappingsSpecImpl
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment
import xyz.wagyourtail.unimined.minecraft.MinecraftExtension
import xyz.wagyourtail.unimined.runs.RunConfig
import xyz.wagyourtail.unimined.runs.RunsExtension
import java.nio.file.Path
import kotlin.reflect.KProperty

val Project.unimined: UniminedExtension
    get() = extensions.getByName("unimined") as UniminedExtension

val Project.uniminedMinecraft: MinecraftExtension
    get() = extensions.getByName("uniminedMinecraft") as MinecraftExtension

val Project.uniminedRuns: RunsExtension
    get() = extensions.getByName("uniminedRuns") as RunsExtension

/** The run config name for [envId]'s [kind] run — `client` for `main`,
 *  `<env>Client` otherwise. */
fun runName(envId: String, kind: String): String =
    if (envId == SourceSet.MAIN_SOURCE_SET_NAME) kind else "$envId${kind.capitalized()}"

/** Apply [action] to every run config belonging to [envId]. */
fun Project.eachRun(envId: String, action: RunConfig.() -> Unit) {
    uniminedRuns.runs.configureEach {
        if (environment.orNull == envId) action()
    }
}

class Platform internal constructor(
    private val project: Project,
    val sourceSet: SourceSet,
    val includeInOutput: Boolean
) {
    val name: String
        get() = sourceSet.name

    val implementation: String
        get() = sourceSet.implementationConfigurationName
    val compileOnly: String
        get() = sourceSet.compileOnlyConfigurationName
    val modImplementation: String
        get() = sourceSet.envConfName("modImplementation")
    val modRuntimeOnly: String
        get() = sourceSet.envConfName("modRuntimeOnly")

    val dep: Any
        get() = sourceSet.output

    val minecraft: MinecraftEnvironment
        get() = project.uniminedMinecraft.environments.getByName(sourceSet.name)

    val supportsJarInJar by lazy {
        project.configurations.findByName(sourceSet.envConfName("include")) != null
    }

    val outputJar: Jar by lazy {
        // identity envs (dev == prod namespace, e.g. mojmap) skip the
        // remap task entirely — the plain jar is the production
        // artifact there (ProductionJarWiring's `onlyIf !identity`)
        val remap = (project.tasks.findByName("remap${name.capitalized()}Jar") as? Jar)
            ?.takeUnless { project.uniminedMinecraft.isIdentityRemap(name).get() }
        (remap ?: project.tasks.findByName(sourceSet.jarTaskName))
            as? Jar ?: error("No remap${name.capitalized()}Jar or ${sourceSet.jarTaskName} task found for platform ${name}")
    }

    class Provider internal constructor(
        private val include: Boolean = true,
        private val callback: (String, Platform) -> Unit,
        private val action: (SourceSet) -> Unit
    ) {
        operator fun provideDelegate(thisRef: PlatformContainer<*>, property: KProperty<*>): Delegate {
            val sourceSet = thisRef.project.sourceSets.maybeCreate(property.name)
            action(sourceSet)
            val platform = Platform(thisRef.project, sourceSet, include)
            callback(platform.name, platform)
            return Delegate(platform)
        }
    }

    class Delegate internal constructor(private val platform: Platform) {
        operator fun getValue(thisRef: PlatformContainer<*>, property: KProperty<*>): Platform {
            if (platform.name != property.name) {
                throw IllegalStateException("Platform delegate reuse: ${platform.name} and ${property.name}")
            }
            return platform
        }
    }
}

@Suppress("UNCHECKED_CAST")
abstract class PlatformContainer<T : PlatformContainer<T>>(val project: Project): Iterable<Platform> {
    private val platforms = mutableMapOf<String, Platform>()

    override fun iterator(): Iterator<Platform> = platforms.values.iterator()

    operator fun invoke(action: T.() -> Unit) = (this as T).action()

    protected fun creating(mappings: Mappings = mojmap, include: Boolean = true, action: MinecraftEnvironment.() -> Unit = {}): Platform.Provider {
        return Platform.Provider(include, platforms::put) { sourceSet ->
            val env = project.uniminedMinecraft.sourceSet(sourceSet.name)
            env.apply {
                version.set(project.prop("${sourceSet.name}_minecraft_version"))
                // every platform env runs the shared `main` mod code —
                // PASS-2 ADAPTATION: upstream 889904d6's combination
                // validation cannot traverse a versionless `main` (dev-ns
                // resolution hits main's spec → missing-version hard-fail)
                // and has no opt-out. combineWith(main) replaced by the
                // mods-group channel: main's classes+resources join the
                // env's own mod group → launch classpath + MOD_CLASSES,
                // same single-mod grouping semantics for dev runs.
                mods {
                    maybeCreate("omnilook").sourceSet("main")
                }
                action()

                mappings(Action<MappingsSpecImpl> { mappings(project, env, this, sourceSet.name) })
            }

            project.eachRun(sourceSet.name) {
                if (this.name == runName(sourceSet.name, "server")) enabled.set(false)
                jvmArgs.add("-Dmixin.debug.export=true")
            }

            // IntelliJ's dependency model recursively iterates raw Paths from Unimined.
            (sourceSet.runtimeClasspath as? UnionFileCollection)?.sources
                ?.filterIsInstance<ConfigurableFileCollection>()
                ?.forEach { files ->
                    files.setFrom(files.from.map {
                        if (it is Path) project.layout.file(project.provider { it.toFile() }) else it
                    })
                }
        }
    }

    protected fun forge(mappings: Mappings = mojmap, include: Boolean = true, action: MinecraftEnvironment.() -> Unit = {}) = creating(mappings, include) {
        action()

        // 1.x also declared `mixinConfig("omnilook.mixins.json")` — 2.x
        // auto-discovers mixin configs from resources
        // (`discoverMixinConfigs`).
        forge(project.prop("${environmentId}_version"))
    }

    protected fun cleanroom(mappings: Mappings = mojmap, include: Boolean = true, action: MinecraftEnvironment.() -> Unit = {}) = creating(mappings, include) {
        action()

        cleanroom(project.prop("${environmentId}_version"))
    }

    protected fun empty(include: Boolean = true, action: (SourceSet) -> Unit = {}) = Platform.Provider(include, platforms::put, action)
}
