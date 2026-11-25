package dev.luna5ama.vibris.common

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

data class ResolvedShaderSource(
    val source: String,
    val path: Path,
    val isOverride: Boolean
)

class ShaderSourceResolver(
    private val captureDir: Path,
    private val shaderOverridePath: Path?,
    private val shaderPasses: Set<String> = emptySet()
) {
    fun resolve(metadata: CaptureMetadata, shaderIndex: Int): ResolvedShaderSource {
        val override = shaderOverridePath
        if (override == null) {
            return resolveCaptured(metadata, shaderIndex)
        }

        if (override.isRegularFile()) {
            return ResolvedShaderSource(override.readText(), override, true)
        }

        check(override.isDirectory()) { "Shader override path is neither a file nor a directory: $override" }

        val shaderMetadata = metadata.shaderMetadata(shaderIndex)
        val passName = shaderMetadata.passName
            ?: if (shaderPasses.isNotEmpty()) {
                return resolveCaptured(metadata, shaderIndex)
            } else {
                error("Capture shader $shaderIndex has no passName metadata; cannot resolve from override directory $override")
            }
        if (shaderPasses.isNotEmpty() && passName !in shaderPasses) {
            return resolveCaptured(metadata, shaderIndex)
        }

        val root = override.resolve("shaders").takeIf { it.isDirectory() } ?: override
        val candidate = resolveDirectoryCandidate(root, shaderMetadata, passName)
            ?: error("Could not find override shader for pass '$passName' in $override")

        val source = if (candidate.startsWith(root)) {
            resolveShaderIncludes(candidate, root)
        } else {
            candidate.readText()
        }
        return ResolvedShaderSource(source, candidate, true)
    }

    private fun resolveCaptured(metadata: CaptureMetadata, shaderIndex: Int): ResolvedShaderSource {
        val extension = stageExtension(metadata.shaderMetadata(shaderIndex).stage)
        val indexed = captureDir.resolve("shader_$shaderIndex.$extension.glsl")
        check(indexed.exists()) { "Capture shader source does not exist: $indexed" }
        return ResolvedShaderSource(indexed.readText(), indexed, false)
    }

    private fun resolveDirectoryCandidate(
        root: Path,
        shaderMetadata: ShaderMetadata,
        passName: String
    ): Path? {
        shaderMetadata.sourcePath
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { sourcePath ->
                val normalized = sourcePath.replace('\\', '/').trimStart('/')
                val candidate = root.resolve(normalized)
                if (candidate.exists()) return candidate
                val fileNameCandidate = root.resolve(Path.of(normalized).fileName)
                if (fileNameCandidate.exists()) return fileNameCandidate
            }

        val direct = root.resolve("$passName.${sourceExtension(shaderMetadata.stage)}")
        if (direct.exists()) return direct

        Files.list(root).use { stream ->
            return stream
                .filter { it.isRegularFile() }
                .filter { it.name.matches(Regex("""(?:\d+_)?${Regex.escape(passName)}\.${sourceExtension(shaderMetadata.stage)}""")) }
                .findFirst()
                .orElse(null)
        }
    }
}

const val SHADER_INCLUDE_RESOLVER_VERSION = 2

private val commentOrString = Regex("""//[^\n]*|/\*[\s\S]*?(?:\*/|\z)|"[^"\n]*"""")
private val continuedLine = Regex("""\\\n""")
private val directiveLine = Regex("""(?m)^[ \t]*(#[ \t]*(\w+)[ \t]*(.*?))[ \t]*$""")
private val quotedInclude = Regex(""""([^"]+)"""")
private val macroName = Regex("""^[A-Za-z_]\w*""")
private val notDefined = Regex("""!\s*defined(?:\s*\(\s*([A-Za-z_]\w*)\s*\)|\s+([A-Za-z_]\w*))""")

private data class Directive(val range: IntRange, val name: String, val argument: String) {
    val opensConditional get() = name == "if" || name == "ifdef" || name == "ifndef"
}

// Only a guard around the entire file can justify skipping its contents.
private fun enclosingGuard(code: String, directives: List<Directive>): String? {
    if (directives.size < 3) return null
    val (opening, definition) = directives
    val closing = directives.last()
    val guard = when (opening.name) {
        "ifndef" -> macroName.matchEntire(opening.argument)?.value
        "if" -> notDefined.matchEntire(opening.argument)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        else -> null
    } ?: return null
    if (definition.name != "define" || macroName.find(definition.argument)?.value != guard ||
        closing.name != "endif" || code.substring(0, opening.range.first).isNotBlank() ||
        code.substring(opening.range.last + 1, definition.range.first).isNotBlank() ||
        code.substring(closing.range.last + 1).isNotBlank()) return null

    var depth = 0
    for (directive in directives) {
        when {
            directive.opensConditional -> depth++
            directive.name == "endif" -> if (--depth == 0 && directive !== closing) return null
            depth == 1 && (directive.name == "elif" || directive.name == "else") -> return null
        }
    }
    return guard.takeIf { depth == 0 }
}

private class IncludeFile(file: Path, root: Path) {
    val source = file.readText().replace("\r\n", "\n").replace('\r', '\n')
    val directives: List<Directive>
    val guard: String?
    val includes: Map<Directive, Path>

    init {
        // GLSL joins continued lines before interpreting comments or directives.
        val splices = continuedLine.findAll(source).mapIndexed { index, match -> match.range.first - 2 * index }.toList()
        val code = commentOrString.replace(source.replace("\\\n", "")) { token ->
            if (token.value.startsWith('"')) token.value
            else buildString(token.value.length) { for (c in token.value) append(if (c == '\n') c else ' ') }
        }
        val logical = directiveLine.findAll(code).map {
            Directive(it.groups[1]!!.range, it.groupValues[2], it.groupValues[3])
        }.toList()
        guard = enclosingGuard(code, logical)
        // Keep original text and line numbers for the driver, including comments around includes.
        var splice = 0
        fun physical(offset: Int): Int {
            while (splice < splices.size && splices[splice] <= offset) splice++
            return offset + 2 * splice
        }
        directives = if (splices.isEmpty()) logical else logical.map {
            it.copy(range = physical(it.range.first)..physical(it.range.last))
        }
        includes = buildMap {
            for (directive in directives) {
                if (directive.name != "include") continue
                val target = quotedInclude.matchEntire(directive.argument)?.groupValues?.get(1) ?: continue
                val path = if (target.startsWith('/')) root.resolve(target.drop(1)) else file.resolveSibling(target)
                put(directive, path.normalize())
            }
        }
    }
}

fun resolveShaderIncludes(path: Path, root: Path): String {
    val files = HashMap<Path, IncludeFile>()
    val visiting = HashSet<Path>()
    val includeRoot = root.toAbsolutePath().normalize()
    fun load(file: Path) {
        if (file in files) return
        check(visiting.add(file)) { "Include cycle detected while resolving $path: $file" }
        val parsed = IncludeFile(file, includeRoot)
        parsed.includes.values.forEach(::load)
        files[file] = parsed
        visiting.remove(file)
    }
    val entry = path.toAbsolutePath().normalize()
    load(entry)

    val output = StringBuilder()
    // Each set contains macros definitely defined in this conditional branch.
    // A possible #undef also invalidates knowledge inherited from enclosing branches.
    val scopes = ArrayDeque<MutableSet<String>>()
    scopes.addLast(HashSet())
    fun expand(file: IncludeFile) {
        file.guard?.let { guard ->
            if (scopes.any { guard in it }) return
            scopes.last().add(guard)
        }
        var start = 0
        for (directive in file.directives) {
            when (directive.name) {
                "if", "ifdef", "ifndef" -> scopes.addLast(HashSet())
                "elif", "else" -> if (scopes.size > 1) scopes.last().clear()
                "endif" -> if (scopes.size > 1) scopes.removeLast()
                "define" -> macroName.find(directive.argument)?.let { scopes.last().add(it.value) }
                "undef" -> macroName.find(directive.argument)?.let { name -> scopes.forEach { it.remove(name.value) } }
                "include" -> {
                    val child = file.includes[directive] ?: continue
                    output.append(file.source, start, directive.range.first)
                    expand(files.getValue(child))
                    start = directive.range.last + 1
                }
            }
        }
        output.append(file.source, start, file.source.length)
        if (!file.source.endsWith('\n')) output.append('\n')
    }
    expand(files.getValue(entry))
    return output.toString()
}

private fun stageExtension(stage: String): String = when (stage) {
    "vertex" -> "vert"
    "tesc" -> "tesc"
    "tese" -> "tese"
    "geometry" -> "geom"
    "fragment" -> "frag"
    else -> "comp"
}

private fun sourceExtension(stage: String): String = when (stage) {
    "vertex" -> "vsh"
    "tesc" -> "tcs"
    "tese" -> "tes"
    "geometry" -> "gsh"
    "fragment" -> "fsh"
    else -> "csh"
}
