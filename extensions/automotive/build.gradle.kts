import com.android.build.api.dsl.ApplicationExtension
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.compile.JavaCompile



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

    private fun enumName(key: String): String = key.uppercase().replace('.', '_').replace('-', '_')

    @TaskAction
    fun generate() {
        val dir = translationsDir.get().asFile
        val root = JsonSlurper().parse(dir.resolve("languages.json")) as Map<*, *>
        val source = root["source"] as? String ?: throw GradleException("languages.json needs a source language")
        if (source != "en") throw GradleException("languages.json: source must be en")
        val languageList = root["languages"] as? List<*> ?: throw GradleException("languages.json needs languages")
        if (languageList.isEmpty()) throw GradleException("languages.json has no languages")
        val languages = languageList.map { raw ->
            val entry = raw as? Map<*, *> ?: throw GradleException("languages.json: each language must be an object")
            val code = entry["code"] as? String ?: throw GradleException("languages.json: a language has no code")
            if (!Regex("[a-z]{2,3}(-[A-Za-z0-9]+)*").matches(code)) throw GradleException("languages.json: bad code $code")
            val name = entry["name"] as? String ?: throw GradleException("languages.json: $code has no name")
            val locale = entry["locale"] as? String ?: throw GradleException("languages.json: $code has no locale")
            val lowercase = entry["lowercase"] as? Boolean ?: throw GradleException("languages.json: $code has no lowercase")
            mapOf("code" to code, "name" to name, "locale" to locale, "lowercase" to lowercase)
        }
        val codes = languages.map { it["code"] as String }
        if (codes.toSet().size != codes.size) throw GradleException("languages.json: duplicate language code")
        if (!codes.contains(source)) throw GradleException("languages.json: source language $source is not listed")
        if (!codes.contains("en")) throw GradleException("languages.json: English en is required as the fallback")

        fun readLanguage(code: String): Map<String, Any> {
            val file = dir.resolve("$code.json")
            if (!file.isFile) throw GradleException("Missing translation file ${file.name}")
            val map = JsonSlurper().parse(file) as? Map<*, *> ?: throw GradleException("${file.name} must be a JSON object")
            val out = LinkedHashMap<String, Any>()
            for ((rawKey, rawValue) in map) {
                val key = rawKey as? String ?: throw GradleException("${file.name}: a key is not a string")
                if (!Regex("[a-z0-9_]+(\\.[a-z0-9_]+)+").matches(key)) throw GradleException("${file.name}: bad key $key")
                out[key] = when (rawValue) {
                    is String -> rawValue
                    is List<*> -> rawValue.map { it as? String ?: throw GradleException("${file.name}: $key list has a non-string") }
                    else -> throw GradleException("${file.name}: $key must be a string or an array of strings")
                }
            }
            return out
        }

        val sourceTexts = readLanguage(source)
        if (sourceTexts.isEmpty()) throw GradleException("$source.json has no texts")
        val keys = sourceTexts.keys.sorted()
        val placeholders = Regex("\\{([0-9]+)\\}")
        fun placeholderSet(value: Any): Set<String> = when (value) {
            is String -> placeholders.findAll(value).map { it.groupValues[1] }.toSet()
            is List<*> -> value.flatMap { placeholderSet(it as String) }.toSet()
            else -> emptySet()
        }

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
                if (value == null) {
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
        val text = StringBuilder()
        text.append("package app.morphe.extension.mapsautomotive.patches;\n\n")
        text.append("/** Generated from src/main/translations by generateTranslations. Do not edit. */\n")
        text.append("public enum Text {\n")
        for ((index, key) in keys.withIndex()) {
            val name = enumName(key)
            val previous = enumNames.put(name, key)
            if (previous != null) throw GradleException("Keys $previous and $key map to the same Java name $name")
            text.append("    ").append(name).append("(").append(javaString(key))
            val isList = sourceTexts.getValue(key) is List<*>
            if (!isList) {
                text.append(", new String[]{")
                text.append(codes.joinToString(", ") { javaString(textsByLanguage.getValue(it).getValue(key) as String) })
                text.append("}")
            } else {
                text.append(", null, new String[][]{")
                text.append(codes.joinToString(", ") { code ->
                    val list = textsByLanguage.getValue(code).getValue(key) as List<*>
                    "{" + list.joinToString(", ") { javaString(it as String) } + "}"
                })
                text.append("}")
            }
            text.append(")").append(if (index == keys.lastIndex) ";" else ",").append("\n")
        }
        text.append("""
    private final String key;
    private final String[] values;
    private final String[][] lists;

    Text(String key, String[] values) {
        this(key, values, null);
    }

    Text(String key, String[] values, String[][] lists) {
        this.key = key;
        this.values = values;
        this.lists = lists;
    }

    public String key() {
        return key;
    }

    public String get(AppLanguage.Language language) {
        if (values == null) throw new IllegalArgumentException(key + " is a text list");
        return values[language.index()];
    }

    /** Replaces {0}, {1}... with the arguments, keeping printf placeholders for a later String.format. */
    public String format(AppLanguage.Language language, Object... args) {
        String text = get(language);
        if (args == null || args.length == 0 || text.indexOf('{') < 0) return text;
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (c == '{') {
                int end = index + 1;
                while (end < text.length() && end - index <= 4 && text.charAt(end) >= '0' && text.charAt(end) <= '9') end++;
                if (end > index + 1 && end < text.length() && text.charAt(end) == '}') {
                    int arg = 0;
                    for (int pos = index + 1; pos < end; pos++) arg = arg * 10 + (text.charAt(pos) - '0');
                    if (arg < args.length) {
                        out.append(args[arg]);
                        index = end;
                        continue;
                    }
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    public String[] lines(AppLanguage.Language language) {
        if (lists == null) throw new IllegalArgumentException(key + " is not a text list");
        return lists[language.index()].clone();
    }
}
""".trimIndent())
        outDir.resolve("Text.java").writeText(text.toString())

        val catalog = buildString {
            append("package app.morphe.extension.mapsautomotive.patches;\n\n")
            append("/** Generated from src/main/translations by generateTranslations. Do not edit. */\n")
            append("final class LanguageCatalog {\n")
            append("    static final String[] CODES = {").append(codes.joinToString(", ") { javaString(it) }).append("};\n")
            append("    static final String[] NAMES = {").append(languages.joinToString(", ") { javaString(it["name"] as String) }).append("};\n")
            append("    static final String[] LOCALES = {").append(languages.joinToString(", ") { javaString(it["locale"] as String) }).append("};\n")
            append("    static final boolean[] LOWERCASE = {").append(languages.joinToString(", ") { (it["lowercase"] as Boolean).toString() }).append("};\n")
            append("\n    private LanguageCatalog() {\n    }\n}\n")
        }
        outDir.resolve("LanguageCatalog.java").writeText(catalog)
    }
}

val generatedTranslationsDir = layout.buildDirectory.dir("generated/source/translations")
val generateTranslations = tasks.register<GenerateTranslations>("generateTranslations") {
    translationsDir.set(layout.projectDirectory.dir("src/main/translations"))
    outputDir.set(generatedTranslationsDir)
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

    sourceSets.getByName("main").java.srcDir(generatedTranslationsDir)
}

tasks.withType<JavaCompile>().configureEach {
    dependsOn(generateTranslations)
}
