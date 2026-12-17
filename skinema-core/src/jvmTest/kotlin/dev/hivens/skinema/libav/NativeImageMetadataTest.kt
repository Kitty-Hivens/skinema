package dev.hivens.skinema.libav

import dev.hivens.skinema.ass.Ass
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.foreign.AddressLayout
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.ValueLayout
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps the GraalVM native-image metadata shipped in the jar in step with the
 * code. A native image resolves only the foreign calls and the reflective
 * lookups registered at build time, so a downcall shape or an upcall target
 * added without updating the file would fail in a consumer's native build and
 * nowhere here. This rebuilds the expected file from what the bindings
 * themselves recorded ([Foreign], [Upcall]), plus the JDK entries for
 * skinema's JavaSound use kept in
 * src/jvmTest/resources/native-image/javasound-entries.txt, and fails when the
 * committed file differs.
 *
 * To regenerate: `SKINEMA_WRITE_NATIVE_METADATA=1 ./gradlew :skinema-core:jvmTest
 * --tests '*NativeImageMetadataTest'`.
 *
 * The rendering test needs the libraries loaded, because a descriptor is
 * recorded when its handle is bound: on a machine without the pinned libav* or
 * without libass it would render a file missing exactly the entries that
 * machine cannot reach. So it skips there, the way every other integration
 * test in this suite does, and CI (which holds decode and subs mandatory on
 * every row) is where it actually runs. The three tests below it need neither
 * library and run everywhere.
 */
class NativeImageMetadataTest {

    @Test
    fun `shipped native-image metadata matches the code`() {
        Fixtures.assumeDecodeEnvironment()
        // Not Fixtures.assumeSubtitleRendering: what this needs is the libass
        // handles bound, not a bundle that can also decode a subtitle stream.
        assumeTrue(Ass.available, "libass not loadable here -- its downcall shapes would be missing")
        forceBindings()

        val expected = render()
        val file = File(METADATA_PATH)
        if (System.getenv("SKINEMA_WRITE_NATIVE_METADATA") == "1") {
            file.parentFile.mkdirs()
            file.writeText(expected)
        }
        check(file.exists()) { "$METADATA_PATH is missing, regenerate it (see the class KDoc)" }
        // A Windows checkout may turn the file's line endings into CRLF.
        assertEquals(expected, file.readText().replace("\r\n", "\n"))
    }

    @Test
    fun `every upcall target is a method matching its descriptor`() {
        forceCallbacks()
        val targets = Upcall.all.filter { it.owner != null }
        assertTrue(targets.isNotEmpty(), "no upcall target was declared")
        for (target in targets) {
            val type = target.descriptor.toMethodType()
            val owner = checkNotNull(target.owner)
            val method = owner.getDeclaredMethod(checkNotNull(target.method), *type.parameterArray())
            assertEquals(type.returnType(), method.returnType, "${owner.name}.${target.method} returns")
            // A static target is resolved with findStatic and an instance one
            // is bound to a receiver, so which it is has to match the class.
            assertEquals(
                target is Upcall.Static,
                Modifier.isStatic(method.modifiers),
                "${owner.name}.${target.method} is static",
            )
        }
    }

    @Test
    fun `downcall handles are only bound where the shapes are recorded`() {
        // Foreign.downcall is called from one place in each of these, so a
        // handle bound anywhere else would be missing from the metadata.
        assertEquals(setOf("Libav.kt", "Ass.kt"), sourcesContaining(".downcallHandle("))
    }

    @Test
    fun `upcall stubs are only built through Upcall`() {
        // Anywhere else and neither the shape nor the target would be recorded.
        assertEquals(setOf("Foreign.kt"), sourcesContaining(".upcallStub("))
    }

    /** The names of the published sources that mention [call]. */
    private fun sourcesContaining(call: String): Set<String> =
        File("src/jvmMain/kotlin").walkTopDown()
            .filter { it.extension == "kt" && call in it.readText() }
            .map { it.name }
            .toSet()

    @Test
    fun `every callback declared in the sources is in the registry`() {
        // The registry only sees a declaration once its owner is initialised.
        // One behind `by lazy`, inside a function, or in a class [forceCallbacks]
        // does not touch would drop out of the metadata without this.
        forceCallbacks()
        val declarations = File("src/jvmMain/kotlin").walkTopDown()
            .filter { it.extension == "kt" }
            .sumOf { file -> file.readLines().count { line -> DECLARATIONS.any { it in line } } }
        assertEquals(declarations, Upcall.all.size)
    }

    /**
     * Initialises everything that declares a callback, which is what puts it in
     * the registry. Needs no native library: [chooseHwFormatUpcall] is a top
     * level value for exactly that reason, [AvioSource] declares its pair in a
     * companion, and [Ass] swallows a load failure of its own.
     */
    private fun forceCallbacks() {
        chooseHwFormatUpcall.descriptor
        Class.forName(AvioSource::class.java.name, true, AvioSource::class.java.classLoader)
        Ass.available
    }

    /**
     * The same for the downcall shapes, which are recorded as the handles are
     * bound -- so this one does load the libraries. [Ass] swallows its own
     * load failure, hence the gate above rather than here.
     */
    private fun forceBindings() {
        forceCallbacks()
        Libav.versions
        Ass.available
    }

    private fun render(): String {
        val downcalls = Foreign.downcallDescriptors.map { signature(it) }.distinct().sorted()
        val upcalls = Upcall.all.map { signature(it.descriptor) }.distinct().sorted()

        val (jdkReflection, jdkResources) = jdkEntries()
        val callbackReflection = Upcall.all
            .filter { it.owner != null }
            .groupBy { checkNotNull(it.owner) }
            .entries.sortedBy { it.key.name }
            .map { (owner, targets) ->
                val methodLines = targets.sortedBy { it.method }.joinToString(",\n") { target ->
                    val types = target.descriptor.toMethodType().parameterList().joinToString(", ") { "\"${it.name}\"" }
                    """        { "name": "${target.method}", "parameterTypes": [$types] }"""
                }
                "    {\n      \"type\": \"${owner.name}\",\n      \"methods\": [\n$methodLines\n      ]\n    }"
            }
        return buildString {
            append("{\n")
            append(section("reflection", callbackReflection + jdkReflection.map { "    $it" }, 2)).append(",\n")
            append(section("resources", jdkResources.map { "    $it" }, 2)).append(",\n")
            append("  \"foreign\": {\n")
            append(section("downcalls", downcalls.map { "      $it" }, 4)).append(",\n")
            append(section("upcalls", upcalls.map { "      $it" }, 4)).append("\n")
            append("  }\n")
            append("}\n")
        }
    }

    /** One array, already-indented [entries] a line each; an empty one stays on its line. */
    private fun section(name: String, entries: List<String>, indent: Int): String {
        val pad = " ".repeat(indent)
        if (entries.isEmpty()) return "$pad\"$name\": []"
        return "$pad\"$name\": [\n" + entries.joinToString(",\n") + "\n$pad]"
    }

    /** The REFLECTION and RESOURCES sections of javasound-entries.txt, one JSON entry per line. */
    private fun jdkEntries(): Pair<List<String>, List<String>> {
        val text = javaClass.getResource("/native-image/javasound-entries.txt")?.readText()
            ?: error("javasound-entries.txt is missing from the test resources")
        val sections = mutableMapOf<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (line in text.lines()) {
            when {
                line.isBlank() || line.startsWith("#") -> Unit
                line == "REFLECTION" || line == "RESOURCES" -> current = sections.getOrPut(line) { mutableListOf() }
                else -> current?.add(line) ?: error("entry before any section: $line")
            }
        }
        return sections["REFLECTION"].orEmpty() to sections["RESOURCES"].orEmpty()
    }

    private fun signature(descriptor: FunctionDescriptor): String {
        val returnType = descriptor.returnLayout().map(::typeName).orElse("void")
        val parameters = descriptor.argumentLayouts().joinToString(", ") { "\"${typeName(it)}\"" }
        return """{ "returnType": "$returnType", "parameterTypes": [$parameters] }"""
    }

    private fun typeName(layout: MemoryLayout): String = when {
        layout is AddressLayout -> "void*"
        layout is ValueLayout -> when (layout.carrier()) {
            Int::class.javaPrimitiveType -> "jint"
            Long::class.javaPrimitiveType -> "jlong"
            Double::class.javaPrimitiveType -> "jdouble"
            Float::class.javaPrimitiveType -> "jfloat"
            Boolean::class.javaPrimitiveType -> "jboolean"
            Byte::class.javaPrimitiveType -> "jbyte"
            Short::class.javaPrimitiveType -> "jshort"
            Char::class.javaPrimitiveType -> "jchar"
            else -> error("no native-image name for $layout")
        }
        else -> error("struct or sequence layouts in a call need their own metadata entry: $layout")
    }

    private companion object {
        const val METADATA_PATH =
            "src/jvmMain/resources/META-INF/native-image/dev.hivens/skinema-core/reachability-metadata.json"

        /** How a callback is declared, for the count the registry is held to. */
        private val DECLARATIONS = listOf("Upcall.Static(", "Upcall.Bound(", "Upcall.Empty(")
    }
}
