import org.gradle.api.Project
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import xyz.wagyourtail.commonskt.matching.FlexVerComparator
import xyz.wagyourtail.commonskt.utils.capitalized
import xyz.wagyourtail.unimined.mapping.MappingsSpecImpl
import xyz.wagyourtail.unimined.minecraft.MinecraftEnvironment

class Mappings(
    private val action: MappingsSpecImpl.(project: Project, env: MinecraftEnvironment, key: String) -> Unit
) {
    /** Apply these mapping actions inside an env's `mappings { }` block —
     *  `env.mappings { mappings(project, env, this, key) }`. */
    operator fun invoke(project: Project, env: MinecraftEnvironment, spec: MappingsSpecImpl, key: String) {
        action(spec, project, env, key)
    }

    operator fun plus(next: Mappings) = Mappings { project, env, key ->
        // inside the spec-receiver lambda, `this` auto-binds as the
        // extension receiver — only the declared params are positional
        this@Mappings.action(project, env, key)
        next.action(this, project, env, key)
    }
}

val mojmap = Mappings { project, env, key ->
    if (!env.obfuscated.get()) {
        return@Mappings
    }
    mojmap()
    project.propn("${key}_parchment_version")?.let { version ->
        parchment(version = version)
    }

    // PASS-3 ADAPTATION: upstream 5d43b0f8's dev-namespace inference can
    // select an intermediate `named` column instead of the terminal mapping
    // layer these sources are written against. Pin the intended terminal ns.
    env.devNamespace.set("mojmap")
}

val searge = Mappings { _, _, _ -> searge() }

val mcp = Mappings { project, env, key ->
    val channel = project.propn("${key}_mcp_channel") ?: "snapshot"
    mcp(channel, version = project.prop("${key}_mcp_version"))
    // PASS-3 ADAPTATION: compile sources are MCP-named, not searge-named.
    env.devNamespace.set("mcp")
}

val feather = Mappings { project, env, key ->
    ornitheGenVersion = 2
    calamus()
    val version = project.propn("${key}_feather_version") ?: project.prop("feather_version")
    feather(version)
    // PASS-3 ADAPTATION: compile sources are feather-gen2-named; upstream's
    // inference otherwise picks loader-contributed/intermediate `named`.
    env.devNamespace.set("featherGen2")
}

val featherForge112Fix = Mappings { _, _, _ ->
    // PASS-3 ADAPTATION: gen-2 feather uses gen-keyed namespace labels.
    stubs("searge", "calamusGen2") {
        c("net/minecraft/entity/item/EntityMinecart") {
            m("getMaxSpeed;()D", "getMaxSpeedForge")
        }
    }
}

val featherForge17Fix = Mappings { _, _, _ ->
    // PASS-3 ADAPTATION: gen-2 feather uses gen-keyed namespace labels.
    stubs("searge", "featherGen2") {
        val cls = "cpw/mods/fml/common/registry/FMLControlledNamespacedRegistry"
        c(cls, cls) {
            m("get;(I)Ljava/lang/Object;", "getControlled")
            m("get;(Ljava/lang/String;)Ljava/lang/Object;", "getControlled")
        }
    }
}

fun Project.prop(name: String): String {
    return propn(name) ?: error("Property $name not found")
}

fun Project.propn(name: String): String? {
    return rootProject.properties[name] as? String
}

// 1.x helpers that didn't survive the 2.0 rewrite — small shims keeping
// the existing call sites working. `capitalized`/`FlexVerComparator`
// now come from commons-kt (on the unimined classpath).

val Project.sourceSets: SourceSetContainer
    get() = extensions.getByType(SourceSetContainer::class.java)

fun String.withSourceSet(sourceSet: SourceSet): String =
    if (sourceSet.name == SourceSet.MAIN_SOURCE_SET_NAME) this
    else this + sourceSet.name.capitalized()

fun String.compareFlexVer(other: String): Int =
    FlexVerComparator.compare(this, other)

/** 2.x env-scoped bucket names are `<env><Base>` (`fabricModImplementation`)
 *  — env id as *prefix*, unlike 1.x's suffix scheme. */
fun SourceSet.envConfName(base: String): String =
    if (name == SourceSet.MAIN_SOURCE_SET_NAME) base else "$name${base.capitalized()}"

/** 2.x `verb<Env>Noun` task naming — `main` elides the env infix. */
fun envTaskName(verb: String, envId: String, noun: String): String =
    verb + (if (envId == SourceSet.MAIN_SOURCE_SET_NAME) "" else envId.capitalized()) + noun

val SourceSet.implementation get() = this.implementationConfigurationName
val SourceSet.compileOnly get() = this.compileOnlyConfigurationName
val SourceSet.modImplementation get() = envConfName("modImplementation")
