import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import groovy.json.JsonException
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.util.Locale

// The extension's texts live in src/main/translations: one JSON file per language, keyed by message, and
// languages.json with the list, names, locales and case-folding of the languages. This task checks them and generates
// the Text and LanguageCatalog classes the extension compiles against, so adding a language only adds its JSON file
// and an entry in languages.json.
abstract class GenerateTranslations : DefaultTask() {
    @get:InputDirectory
    abstract val translationsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private fun javaString(value: String): String {
        val out = StringBuilder("\"")
        for (c in value) {
            when (c) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000c' -> out.append("\\f")
                else -> if (c.code < 0x20) out.append(String.format("\\u%04x", c.code)) else out.append(c)
            }
        }
        return out.append('"').toString()
    }

    private fun enumName(key: String): String = key.uppercase().replace('.', '_')

    private fun readJson(file: File): Map<*, *> {
        if (!file.isFile) throw GradleException("Missing translation file ${file.name}")
        // Some editors start a file with a byte order mark.
        val content = file.readText().removePrefix("\uFEFF")
        val json = try {
            JsonSlurper().parseText(content)
        } catch (error: JsonException) {
            throw GradleException("${file.name} is not valid JSON: ${error.message}", error)
        }
        // The reader keeps the last of two equal keys without a word.
        val twice = Regex("(?m)^\\s*\"([a-z0-9_.]+)\"\\s*:").findAll(content).map { it.groupValues[1] }.groupingBy { it }.eachCount()
            .filter { it.value > 1 && '.' in it.key }.keys
        if (twice.isNotEmpty()) throw GradleException("${file.name}: more than one ${twice.take(5).joinToString()}")
        return json as? Map<*, *> ?: throw GradleException("${file.name} must be a JSON object")
    }

    @TaskAction
    fun generate() {
        val dir = translationsDir.get().asFile
        val root = readJson(dir.resolve("languages.json"))
        val source = root["source"] as? String ?: throw GradleException("languages.json needs a source language")
        if (source != "en") throw GradleException("languages.json: source must be en")
        val languageList = root["languages"] as? List<*> ?: throw GradleException("languages.json needs languages")
        if (languageList.isEmpty()) throw GradleException("languages.json has no languages")
        val languages = languageList.map { raw ->
            val entry = raw as? Map<*, *> ?: throw GradleException("languages.json: each language must be an object")
            val code = entry["code"] as? String ?: throw GradleException("languages.json: a language has no code")
            // The app compares it with the head unit's language, which Android gives in its shortest form, and adds the head unit's region.
            if (!Regex("[a-z]{2,3}").matches(code)) throw GradleException("languages.json: code $code must be 2 or 3 small letters, such as pt")
            Locale.getISOLanguages().firstOrNull { code.length == 3 && Locale.forLanguageTag(it).isO3Language == code }
                ?.let { throw GradleException("languages.json: code $code must be its two-letter form $it") }
            val name = entry["name"] as? String ?: throw GradleException("languages.json: $code has no name")
            val locale = entry["locale"] as? String ?: throw GradleException("languages.json: $code has no locale")
            if (Locale.forLanguageTag(locale).language != Locale.forLanguageTag(code).language) {
                throw GradleException("languages.json: locale $locale must be $code or $code and a region, such as pt-BR")
            }
            val lowercase = entry["lowercase"] as? Boolean ?: throw GradleException("languages.json: $code has no lowercase")
            mapOf("code" to code, "name" to name, "locale" to locale, "lowercase" to lowercase)
        }
        val codes = languages.map { it["code"] as String }
        if (codes.toSet().size != codes.size) throw GradleException("languages.json: duplicate language code")
        if (!codes.contains(source)) throw GradleException("languages.json: source language $source is not listed")

        fun parts(value: Any): List<String> = if (value is List<*>) value.map { it as String } else listOf(value as String)

        fun readLanguage(code: String): Map<String, Any> {
            val file = dir.resolve("$code.json")
            val map = readJson(file)
            val out = LinkedHashMap<String, Any>()
            for ((rawKey, rawValue) in map) {
                val key = rawKey as? String ?: throw GradleException("${file.name}: a key is not a string")
                if (!Regex("[a-z0-9_]+(\\.[a-z0-9_]+)+").matches(key)) throw GradleException("${file.name}: bad key $key")
                out[key] = when (rawValue) {
                    is String -> rawValue
                    is List<*> -> rawValue.map { it as? String ?: throw GradleException("${file.name}: $key list has a non-string") }
                    else -> throw GradleException("${file.name}: $key must be a string or an array of strings")
                }
                // Whole sentences: a text with a space or line break at an end is a part of one, which another language may
                // need to put elsewhere.
                if (parts(out.getValue(key)).any { it != it.trim() }) {
                    throw GradleException("${file.name}: $key starts or ends with a space or a line break")
                }
            }
            return out
        }

        val sourceTexts = readLanguage(source)
        if (sourceTexts.isEmpty()) throw GradleException("$source.json has no texts")
        sourceTexts.entries.firstOrNull { "" in parts(it.value) }?.let { throw GradleException("$source.json: ${it.key} is empty") }
        val keys = sourceTexts.keys.sorted()
        val placeholders = Regex("\\{([0-9]+)\\}")
        fun placeholderSet(value: Any): Set<String> =
            parts(value).flatMap { text -> placeholders.findAll(text).map { it.groupValues[1] } }.toSet()

        val textsByLanguage = LinkedHashMap<String, Map<String, Any>>()
        textsByLanguage[source] = sourceTexts
        for (code in codes) {
            if (code == source) continue
            val texts = readLanguage(code)
            val unknown = texts.keys.filter { it !in sourceTexts }
            if (unknown.isNotEmpty()) throw GradleException("$code.json has keys not in $source.json: ${unknown.take(5).joinToString()}")
            val complete = LinkedHashMap<String, Any>()
            var missingCount = 0
            for (key in keys) {
                val fallback = sourceTexts.getValue(key)
                val value = texts[key]
                // An empty text is one not translated yet.
                if (value == null || "" in parts(value)) {
                    missingCount++
                    complete[key] = fallback
                    continue
                }
                if ((value is List<*>) != (fallback is List<*>)) throw GradleException("$code.json: $key must match $source.json's type")
                if (value is List<*> && fallback is List<*> && value.size != fallback.size) {
                    throw GradleException("$code.json: $key must have ${fallback.size} entries")
                }
                val expected = placeholderSet(fallback)
                val actual = placeholderSet(value)
                if (expected != actual) throw GradleException("$code.json: $key placeholders $actual differ from $expected")
                complete[key] = value
            }
            if (missingCount > 0) logger.lifecycle("Translations: $code is missing $missingCount texts, using $source for them")
            textsByLanguage[code] = complete
        }

        val outDir = outputDir.get().asFile
        outDir.deleteRecursively()
        outDir.mkdirs()

        val enumNames = HashMap<String, String>()
        for (key in keys) {
            val previous = enumNames.put(enumName(key), key)
            if (previous != null) throw GradleException("Keys $previous and $key map to the same Java name ${enumName(key)}")
        }
        val header = "package app.morphe.extension.mapsautomotive.patches;\n\n" +
            "/** Generated from src/main/translations by generateTranslations. Do not edit. */\n"

        // Texts and lists have a type each, so a list asked for as a text does not compile.
        fun keyClass(name: String, values: List<String>, type: String, table: String) = buildString {
            append(header).append("public enum ").append(name).append(" {\n")
            append(values.joinToString(",\n", postfix = ";\n") { "    " + enumName(it) })
            append("\n    ").append(type).append(" get(AppLanguage.Language language) {\n")
            append("        return LanguageCatalog.").append(table).append("(language.index())[ordinal()];\n    }\n}\n")
        }
        val (listKeys, textKeys) = keys.partition { sourceTexts.getValue(it) is List<*> }
        outDir.resolve("Text.java").writeText(keyClass("Text", textKeys, "String", "texts"))
        outDir.resolve("TextList.java").writeText(keyClass("TextList", listKeys, "String[]", "lists"))

        // One class per language, in the order of the keys: Android loads only the language in use, and the number of
        // languages does not reach Java's size limit for one method.
        fun languageClass(code: String) = "Texts" + code.replaceFirstChar { it.uppercase() }
        for (code in codes) {
            val texts = textsByLanguage.getValue(code)
            outDir.resolve(languageClass(code) + ".java").writeText(buildString {
                append(header).append("final class ").append(languageClass(code)).append(" {\n    static final String[] TEXTS = {\n")
                for (key in textKeys) append("        ").append(javaString(texts.getValue(key) as String)).append(",\n")
                append("    };\n    static final String[][] LISTS = {\n")
                for (key in listKeys) {
                    append((texts.getValue(key) as List<*>).joinToString(", ", "        {", "},\n") { javaString(it as String) })
                }
                append("    };\n}\n")
            })
        }

        val catalog = buildString {
            append(header).append("final class LanguageCatalog {\n")
            append("    static final String[] CODES = {").append(codes.joinToString(", ") { javaString(it) }).append("};\n")
            append("    static final String[] NAMES = {").append(languages.joinToString(", ") { javaString(it["name"] as String) }).append("};\n")
            append("    static final String[] LOCALES = {").append(languages.joinToString(", ") { javaString(it["locale"] as String) }).append("};\n")
            append("    static final boolean[] LOWERCASE = {").append(languages.joinToString(", ") { (it["lowercase"] as Boolean).toString() }).append("};\n")
            for ((name, field, type) in listOf(Triple("texts", "TEXTS", "String[]"), Triple("lists", "LISTS", "String[][]"))) {
                append("\n    static ").append(type).append(" ").append(name).append("(int language) {\n        switch (language) {\n")
                codes.forEachIndexed { index, code -> append("            case $index: return ${languageClass(code)}.$field;\n") }
                append("            default: throw new IllegalArgumentException(\"No language \" + language);\n        }\n    }\n")
            }
            append("\n    private LanguageCatalog() {\n    }\n}\n")
        }
        outDir.resolve("LanguageCatalog.java").writeText(catalog)
    }
}

val generateTranslations = tasks.register<GenerateTranslations>("generateTranslations") {
    translationsDir.set(layout.projectDirectory.dir("src/main/translations"))
}

dependencies {
    implementation(libs.morphe.extensions.library)
    implementation(project(":extensions:shared:library"))
    compileOnly(libs.annotation)
}

// The problem report's server, set when the bundle is built and never committed: the Gradle
// properties mapsCarReportUrl and mapsCarReportKeyFile (the key is the file's first line), or the
// environment variables MAPS_CAR_REPORT_URL and MAPS_CAR_REPORT_KEY. Without them the app has no
// send button, so a build from this source never sends reports to someone else's server.
val reportUrl = (providers.gradleProperty("mapsCarReportUrl").orNull
    ?: providers.environmentVariable("MAPS_CAR_REPORT_URL").orNull)?.trim().orEmpty()
val reportKey = providers.gradleProperty("mapsCarReportKeyFile").orNull?.let { path ->
    val keyFile = file(path.trim())
    if (!keyFile.isFile) throw GradleException("mapsCarReportKeyFile is not a file: $keyFile")
    keyFile.useLines { lines -> lines.firstOrNull() }?.trim().orEmpty()
} ?: providers.environmentVariable("MAPS_CAR_REPORT_KEY").orNull?.trim().orEmpty()

if (reportUrl.isEmpty() != reportKey.isEmpty()) {
    throw GradleException("Set both the problem report URL and key, or neither (docs/build-setup.md)")
}
if (reportUrl.isNotEmpty()) {
    if (!Regex("https://[A-Za-z0-9.-]+").matches(reportUrl)) {
        throw GradleException("The problem report URL must be https://<host> without a path")
    }
    if (!Regex("[A-Za-z0-9_-]{32,}").matches(reportKey)) {
        throw GradleException("The problem report key must be 32 or more URL-safe base64 characters")
    }
}
logger.lifecycle(
    "Maps Car problem report: " +
        if (reportUrl.isEmpty()) "not configured (no send button)" else "configured for ${reportUrl.removePrefix("https://")}",
)

// The public repository (gradle.properties): the report screen's link and the QR code of a new issue.
val projectUrl = providers.gradleProperty("projectUrl").get().trim()
if (!Regex("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(projectUrl) || projectUrl.endsWith(".git")) {
    throw GradleException("projectUrl must be https://github.com/<owner>/<repository>, without .git or a trailing slash")
}

// The in-app update (gradle.properties): the SHA-256 of the signing certificate that an APK offered by the report
// server must have. Empty: the app never asks the server for an APK and says to patch with Morphe Desktop.
val apkUpdateSigner = providers.gradleProperty("apkUpdateSigner").orNull?.trim()?.lowercase().orEmpty()
if (apkUpdateSigner.isNotEmpty()) {
    if (!Regex("[0-9a-f]{64}").matches(apkUpdateSigner)) {
        throw GradleException("apkUpdateSigner must be the APK certificate's SHA-256, 64 hex digits")
    }
}
logger.lifecycle(
    "Maps Car in-app update: " + when {
        apkUpdateSigner.isEmpty() -> "off (no apkUpdateSigner)"
        reportUrl.isEmpty() -> "off (no report server, which offers the APK)"
        else -> "APKs signed by ${apkUpdateSigner.take(12)}… from the report server"
    },
)

configure<ApplicationExtension> {
    namespace = "app.morphe.extension"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        buildConfigField("String", "MAPS_CAR_REPORT_URL", "\"$reportUrl\"")
        buildConfigField("String", "MAPS_CAR_REPORT_KEY", "\"$reportKey\"")
        buildConfigField("String", "MAPS_CAR_PROJECT_URL", "\"$projectUrl\"")
        buildConfigField("String", "MAPS_CAR_APK_SIGNER", "\"$apkUpdateSigner\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The generated classes join each variant's Java sources; the Android plugin sets the task's output folder and order.
configure<ApplicationAndroidComponentsExtension> {
    onVariants { variant ->
        variant.sources.java?.addGeneratedSourceDirectory(generateTranslations, GenerateTranslations::outputDir)
    }
}
