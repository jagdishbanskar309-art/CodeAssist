// Android launcher: a Compose Android application that renders the reusable IDE UI (:ide-ui) — the same
// commonMain composables the desktop launcher uses — over an Android [AndroidIdeBackend]. It is the
// Android counterpart to :ide-desktop. Under AGP 9, Kotlin is built into `com.android.application` (no
// kotlin-android plugin); Compose comes from the Compose Multiplatform + Compose-compiler plugins.
import com.android.build.gradle.internal.tasks.factory.dependsOn
import org.gradle.api.attributes.java.TargetJvmEnvironment
import java.io.File
import java.net.URI
import java.net.URL
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.compose)
    id("dev.ide.kotlinc-art")
    alias(libs.plugins.google.services) apply false
}

configurations.matching {
    it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath")
}.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-parcelize-runtime")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-android-extensions-runtime")
}

val hasFirebaseConfig = file("google-services.json").exists()
if (hasFirebaseConfig) {
    apply(plugin = "com.google.gms.google-services")
} else {
    logger.lifecycle("ide-android: no google-services.json — building without push notifications.")
}

// --- kotlin-stdlib asset ------------------------------------------------------------------------
val kotlinStdlibArtifact: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { kotlinStdlibArtifact(libs.kotlin.stdlib) { isTransitive = false } }

val bundleKotlinStdlibAsset = tasks.register<Copy>("bundleKotlinStdlibAsset") {
    description = "Stage kotlin-stdlib.jar into a generated assets dir for the on-device Kotlin-compiler spike."
    from(kotlinStdlibArtifact.elements.map { it.single().asFile })
    into(layout.buildDirectory.dir("kotlin-stdlib-asset"))
    rename { "kotlin-stdlib.jar" }
}

// --- The bundled platform jar --------------------------------------------------------------------
val stripAndroidJarAsset = tasks.register<Zip>("stripAndroidJarAsset") {
    description = "Stage android.jar into the APK assets without the framework resource files."
    archiveFileName.set("android.jar")
    destinationDirectory.set(layout.buildDirectory.dir("android-jar-asset"))
    from(provider { zipTree(layout.projectDirectory.file("src/main/sdk/android.jar")) }) {
        exclude("res/**", "assets/**", "NOTICES/**")
    }
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
}

// --- Prebuilt index segments for the bundled jars -------------------------------------------------
val prebuiltIndexTool: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
        attribute(
            TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
            objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM),
        )
        attribute(org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.attribute, org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.jvm)
    }
}
dependencies { prebuiltIndexTool(project(":ide-core")) }

val generatePrebuiltIndexAsset = tasks.register<JavaExec>("generatePrebuiltIndexAsset") {
    description = "Index the bundled jars with the IDE's own extensions into a prebuilt segment-store asset."
    val androidJar = stripAndroidJarAsset.flatMap { it.archiveFile }
    val lambdaStubs = layout.projectDirectory.file("src/main/assets/core-lambda-stubs.jar")
    val outZip = layout.buildDirectory.file("prebuilt-index-asset/index-prebuilt.zip")
    classpath = prebuiltIndexTool
    mainClass.set("dev.ide.core.PrebuiltIndexSegments")
    inputs.file(androidJar).withPropertyName("androidJar").withPathSensitivity(PathSensitivity.NONE)
    inputs.file(lambdaStubs).withPropertyName("lambdaStubs").withPathSensitivity(PathSensitivity.NONE)
    inputs.files(prebuiltIndexTool).withPropertyName("tool").withNormalizer(ClasspathNormalizer::class)
    outputs.file(outZip).withPropertyName("prebuiltIndex")
    outputs.cacheIf("the segments are a pure function of the bundled jars and the indexing code") { true }
    maxHeapSize = "2g"
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(outZip.get().asFile.absolutePath, androidJar.get().asFile.absolutePath, lambdaStubs.asFile.absolutePath)
    })
}

// --- Compose runtime asset -----------------------------------------------------------------------
val composeRuntimeArtifact: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { composeRuntimeArtifact(libs.compose.runtime.desktop) { isTransitive = false } }

val bundleComposeRuntimeAsset = tasks.register<Copy>("bundleComposeRuntimeAsset") {
    description = "Stage the Compose runtime JAR as an asset for the on-device Compose-compile spike."
    from(composeRuntimeArtifact.elements.map { it.single().asFile })
    into(layout.buildDirectory.dir("compose-runtime-asset"))
    rename { "compose-runtime.jar" }
}

// --- Android compose-runtime classes.jar ---------------------------------------------------------
val vmSpikeComposeRuntimeAar: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies { vmSpikeComposeRuntimeAar("androidx.compose.runtime:runtime-android:1.10.5@aar") }

val bundleVmSpikeComposeRuntimeAsset = tasks.register<Copy>("bundleVmSpikeComposeRuntimeAsset") {
    description = "Stage the androidx compose-runtime classes.jar as an androidTest asset for the VM interpret spike."
    from(vmSpikeComposeRuntimeAar.elements.map { zipTree(it.single().asFile) }) { include("classes.jar") }
    rename { "compose-runtime-android.jar" }
    into(layout.buildDirectory.dir("vm-spike-asset/vmbench"))
}

// --- Android material3 classes.jar ---------------------------------------------------------------
val vmSpikeMaterial3Aar: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies { vmSpikeMaterial3Aar("androidx.compose.material3:material3-android:1.4.0-beta01@aar") }

// --- owned java.awt/javax.swing fixture ----------------------------------------------------------
val bundleAwtFixtureAsset = tasks.register<Copy>("bundleAwtFixtureAsset") {
    description = "Stage :awt-toolkit's compiled Swing fixture as an androidTest asset for AwtToolkitArtSpike."
    dependsOn(":awt-toolkit:testClasses")
    from(project(":awt-toolkit").layout.buildDirectory.dir("classes/java/test/swingfixture")) {
        include("SwingFixture*.class")
    }
    into(layout.buildDirectory.dir("vm-spike-asset/awt"))
}

val bundleVmSpikeMaterial3Asset = tasks.register<Copy>("bundleVmSpikeMaterial3Asset") {
    description = "Stage the androidx material3 classes.jar as an androidTest asset for the VM Button interpret spike."
    from(vmSpikeMaterial3Aar.elements.map { zipTree(it.single().asFile) }) { include("classes.jar") }
    rename { "material3-android.jar" }
    into(layout.buildDirectory.dir("vm-spike-asset/vmbench"))
}

// --- unit-test runner + interpreted-reflection fixtures ------------------------------------------
val testRunSpikeJars: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { testRunSpikeJars(libs.junit4) }
val bundleTestRunSpikeAsset = tasks.register<Copy>("bundleTestRunSpikeAsset") {
    description = "Stage the JUnit runner and reflection fixtures, plus junit/hamcrest jars, for TestRunnerArtSpike."
    dependsOn(":jvm-build:testClasses", ":jvm-interp:testClasses")
    into(layout.buildDirectory.dir("vm-spike-asset/testrun"))
    from(project(":jvm-build").layout.buildDirectory.dir("classes/kotlin/test")) {
        include("dev/ide/build/jvm/test/fixtures/RuleFixture*.class", "dev/ide/build/jvm/test/fixtures/RulePrivateFixture*.class")
        include("dev/ide/build/jvm/test/fixtures/BacktickFixture*.class")
        into("classes")
    }
    from(project(":jvm-interp").layout.buildDirectory.dir("classes/java/test")) {
        include("dev/ide/jvm/fixtures/ReflectMethods*.class", "dev/ide/jvm/fixtures/ReflectMembers*.class")
        include("dev/ide/jvm/fixtures/ReflectNesting*.class", "dev/ide/jvm/fixtures/Handles*.class")
        include("dev/ide/jvm/fixtures/VarHandles*.class", "dev/ide/jvm/fixtures/Updaters*.class")
        into("classes")
    }
    from(testRunSpikeJars) { into("jars") }
}
tasks.matching { it.name.endsWith("AndroidTestAssets") }.configureEach { dependsOn(bundleTestRunSpikeAsset) }

// --- Java 17 to 21 fixtures ----------------------------------------------------------------------
val java21SpikeExpectations = tasks.register<JavaExec>("java21SpikeExpectations") {
    description = "Record what :jvm-interp's Java 21 fixtures return on a real JVM, for Java21ArtSpike."
    dependsOn(":jvm-interp:testClasses", ":jvm-interp:classes")
    val jvmInterp = project(":jvm-interp").layout.buildDirectory
    val out = layout.buildDirectory.file("vm-spike-asset/java21/expected.properties")
    classpath = files(jvmInterp.dir("classes/java/test"), jvmInterp.dir("classes/java/main"))
    mainClass.set("dev.ide.jvm.fixtures.Expectations")
    inputs.files(classpath)
    outputs.file(out)
    argumentProviders.add(CommandLineArgumentProvider { listOf(out.get().asFile.absolutePath) })
}
val bundleJava21SpikeAsset = tasks.register<Copy>("bundleJava21SpikeAsset") {
    description = "Stage :jvm-interp's Java 21 fixtures for Java21ArtSpike."
    dependsOn(":jvm-interp:testClasses", java21SpikeExpectations)
    into(layout.buildDirectory.dir("vm-spike-asset/java21/classes"))
    from(project(":jvm-interp").layout.buildDirectory.dir("classes/java/test")) {
        include(
            "dev/ide/jvm/fixtures/Java21*.class", "dev/ide/jvm/fixtures/Structured*.class",
            "dev/ide/jvm/fixtures/PatternSwitch*.class", "dev/ide/jvm/fixtures/ThreadLoad*.class",
        )
    }
}
tasks.matching { it.name.endsWith("AndroidTestAssets") }.configureEach { dependsOn(bundleJava21SpikeAsset) }

// --- Full Compose stack, Android variants --------------------------------------------------------
val vmStackAar: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
        attribute(com.android.build.api.attributes.BuildTypeAttr.ATTRIBUTE, objects.named(com.android.build.api.attributes.BuildTypeAttr::class.java, "release"))
        attribute(org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.attribute, org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm)
    }
}
dependencies { vmStackAar("androidx.compose.material3:material3-android:1.5.0-alpha24") }
val bundleVmStackAsset = tasks.register("bundleVmStackAsset") {
    description = "Stage the transitive Compose stack (Android variants) as androidTest assets so the VM can interpret foundation/ui."
    val outDir = layout.buildDirectory.dir("vm-spike-asset/vmstack")
    val artifacts = vmStackAar.incoming.artifacts
    inputs.files(artifacts.artifactFiles)
    outputs.dir(outDir)
    doLast {
        val dst = outDir.get().asFile
        dst.mkdirs()
        dst.listFiles()?.forEach { it.delete() }
        artifacts.artifacts.forEach { ra ->
            val f = ra.file
            val id = ra.id.componentIdentifier.displayName.replace(Regex("[^A-Za-z0-9.-]"), "_")
            when {
                f.name.endsWith(".aar") -> copy { from(zipTree(f)) { include("classes.jar") }; into(dst); rename { "$id.jar" } }
                f.name.endsWith(".jar") -> copy { from(f); into(dst); rename { "$id.jar" } }
            }
        }
    }
}

// --- Moshi runtime jars --------------------------------------------------------------------------
val moshiArtLibs: Configuration by configurations.creating {
    isCanBeConsumed = false; isCanBeResolved = true; isTransitive = true
}
dependencies { moshiArtLibs("com.squareup.moshi:moshi:1.15.2") }
val kspArtLibs = mapOf(
    "room" to libs.room.runtime, "room3" to libs.room3.runtime, "hilt" to libs.hilt.core, "glide" to libs.glide.annotations,
).mapValues { (id, dep) ->
    configurations.create("kspArtLibs_$id") { isCanBeConsumed = false; isCanBeResolved = true }
        .also { dependencies.add(it.name, dep) }
}
val bundleKspLibsAsset = tasks.register<Copy>("bundleKspLibsAsset") {
    description = "Stage the Room/Room 3/Hilt/Glide runtime jars as an androidTest asset for the KSP-on-ART spike."
    into(layout.buildDirectory.dir("moshi-libs-asset/ksp-libs"))
    for ((id, cfg) in kspArtLibs) {
        from(provider { cfg.filter { it.name.endsWith(".jar") && !it.name.startsWith("kotlin-stdlib") } }) { into(id) }
    }
}
val bundleMoshiLibsAsset = tasks.register<Copy>("bundleMoshiLibsAsset") {
    description = "Stage the Moshi runtime jars (moshi + okio) as an androidTest asset for the KSP-on-ART spike."
    from(provider { moshiArtLibs.filter { it.name.endsWith(".jar") } })
    into(layout.buildDirectory.dir("moshi-libs-asset/moshi-libs"))
}

// --- applog-runtime asset ------------------------------------------------------------------------
val appLogRuntimeArtifact: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { appLogRuntimeArtifact(project(":applog-runtime")) }

val bundleAppLogRuntimeAsset = tasks.register<Copy>("bundleAppLogRuntimeAsset") {
    description = "Stage the :applog-runtime jar as an asset (the debug-only in-app log bridge)."
    from(appLogRuntimeArtifact)
    into(layout.buildDirectory.dir("applog-runtime-asset"))
    rename { "applog-runtime.jar" }
}

// --- kotlinc resources asset ---------------------------------------------------------------------
val kotlincCompilerResources: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { kotlincCompilerResources(project(path = ":kotlin-compiler-deps", configuration = "kotlincResourcesElements")) }

val bundleKotlincResourcesAsset = tasks.register<Copy>("bundleKotlincResourcesAsset") {
    description = "Stage :kotlin-compiler-deps' kotlinc-resources.zip into a generated assets dir."
    from(kotlincCompilerResources)
    into(layout.buildDirectory.dir("kotlinc-resources-asset"))
}

// --- R8 tool dexed as an asset -------------------------------------------------------------------
val r8DexTool: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies { r8DexTool(libs.android.r8) { isTransitive = false } }

// --- Pre-dexed bundled jars ----------------------------------------------------------------------
fun predexBundledJar(taskName: String, jars: Configuration, outName: String) = tasks.register<JavaExec>(taskName) {
    description = "D8-dex the bundled $outName jar into a predexed/$outName.dex.zip asset."
    val outZip = layout.buildDirectory.file("predexed-asset/predexed/$outName.dex.zip")
    classpath = r8DexTool
    mainClass.set("com.android.tools.r8.D8")
    inputs.files(jars).withPropertyName("jar").withNormalizer(ClasspathNormalizer::class)
    outputs.file(outZip).withPropertyName("dexZip")
    outputs.cacheIf("a pure function of the pinned D8 and one jar") { true }
    doFirst {
        val out = outZip.get().asFile
        out.parentFile.mkdirs(); out.delete()
        args = listOf("--debug", "--min-api", "26", "--output", out.absolutePath, jars.singleFile.absolutePath)
    }
}
val predexKotlinStdlib = predexBundledJar("predexKotlinStdlib", kotlinStdlibArtifact, "kotlin-stdlib")
val predexAppLogRuntime = predexBundledJar("predexAppLogRuntime", appLogRuntimeArtifact, "applog-runtime")

val r8StaxRuntime: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    r8StaxRuntime(libs.stax.api)
    r8StaxRuntime(libs.aalto.xml)
    r8StaxRuntime(libs.stax2.api)
}

val patchR8ForArt = tasks.register<dev.ide.build.kotlinc.ArtPatchJarTask>("patchR8ForArt") {
    description = "Apply the ART bytecode passes to the R8 jar the forked dexer and shrinker run."
    dependsOn(":lang-jdt:compileJava")
    inputJar.from(r8DexTool)
    shims.from(
        project(":lang-jdt").layout.buildDirectory.dir("classes/java/main").map {
            fileTree(it) { include("dev/ide/lang/jdt/compat/InputStreamCompat*.class") }
        },
    )
    outputJar.set(layout.buildDirectory.file("r8-art/r8-art.jar"))
}

val bundleR8DexAsset = tasks.register<JavaExec>("bundleR8DexAsset") {
    description = "D8-dex the R8 tool jar, with its resources, into a forked-VM-loadable r8.dex.zip asset."
    val outZip = layout.buildDirectory.file("r8-dex-asset/r8.dex.zip")
    val dexOnlyZip = layout.buildDirectory.file("r8-dex-asset/r8-dex-only.zip")
    classpath = r8DexTool
    mainClass.set("com.android.tools.r8.D8")
    inputs.files(r8DexTool).withPropertyName("r8Tool").withNormalizer(ClasspathNormalizer::class)
    val patchedR8 = patchR8ForArt.flatMap { it.outputJar }
    inputs.file(patchedR8).withPropertyName("patchedR8").withNormalizer(ClasspathNormalizer::class)
    inputs.files(r8StaxRuntime).withPropertyName("staxRuntime").withNormalizer(ClasspathNormalizer::class)
    outputs.file(outZip).withPropertyName("r8DexZip")
    outputs.cacheIf("r8.dex.zip is a pure function of the pinned r8 + StAX jars") { true }
    doFirst {
        val dexOnly = dexOnlyZip.get().asFile
        dexOnly.parentFile.mkdirs(); dexOnly.delete()
        args = listOf(
            "--release",
            "--min-api", "26",
            "--output", dexOnly.absolutePath,
            patchedR8.get().asFile.absolutePath,
        ) + r8StaxRuntime.files.map { it.absolutePath }
    }
    doLast {
        val dexOnly = dexOnlyZip.get().asFile
        val out = outZip.get().asFile
        out.delete()
        val written = HashSet<String>()
        ZipOutputStream(out.outputStream().buffered()).use { zos ->
            fun copyEntries(from: File, keep: (ZipEntry) -> Boolean) {
                ZipFile(from).use { zf ->
                    zf.entries().asSequence().filter { !it.isDirectory && keep(it) }.forEach { e ->
                        if (!written.add(e.name)) return@forEach
                        zos.putNextEntry(ZipEntry(e.name))
                        zf.getInputStream(e).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }
            copyEntries(dexOnly) { it.name.endsWith(".dex") }
            copyEntries(r8DexTool.singleFile) { !it.name.endsWith(".class") && it.name != "META-INF/MANIFEST.MF" }
            r8StaxRuntime.files.forEach { jar -> copyEntries(jar) { it.name.startsWith("META-INF/services/javax.xml.stream.") } }
        }
        dexOnly.delete()
        logger.lifecycle("bundleR8DexAsset: ${out.name} = ${out.length() / (1024 * 1024)}MB (dex + jar resources)")
    }
}

// --- JetBrains Mono fonts & drawables as Compose-resource assets ---------------------------------
val bundleComposeFontsAsset = tasks.register<Copy>("bundleComposeFontsAsset") {
    description = "Stage :ide-ui's JetBrains Mono compose-resource fonts into the APK assets (Android packaging gap)."
    from(project(":ide-ui-resources").layout.projectDirectory.dir("src/commonMain/composeResources/font")) {
        include("*.ttf")
    }
    into(layout.buildDirectory.dir("compose-fonts-asset/composeResources/dev.ide.ui.generated.resources/font"))
}

val bundleComposeDrawablesAsset = tasks.register<Copy>("bundleComposeDrawablesAsset") {
    description = "Stage :ide-ui's compose-resource drawables (sample previews) into the APK assets (Android packaging gap)."
    from(project(":ide-ui-resources").layout.projectDirectory.dir("src/commonMain/composeResources/drawable")) {
        include("*.png")
    }
    into(layout.buildDirectory.dir("compose-drawables-asset/composeResources/dev.ide.ui.generated.resources/drawable"))
}

val DEFAULT_AI_PROXY_URL = "https://codeassist-ai-proxy.lucena-tyronscott.workers.dev"

android {
    namespace = "dev.ide.android"
    compileSdk = 36
    compileSdkMinor = 1

    defaultConfig {
        // Custom Application ID so your ad-free IDE installs alongside official CodeAssist
        applicationId = "com.myide.code"
        minSdk = 26
        targetSdk = 36
        versionCode = 152
        versionName = "3.58.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val defaultSupabaseUrl = "https://lqlpkeummmmglikumotx.supabase.co"
        val supabaseUrl = (findProperty("SUPABASE_URL") as String?) ?: System.getenv("SUPABASE_URL")
            ?: defaultSupabaseUrl
        val supabaseKey = (findProperty("SUPABASE_KEY") as String?) ?: System.getenv("SUPABASE_KEY")
            ?: "sb_publishable_5T14bUAG6fOGz47kwYzG7A_25dj3ap4"
        buildConfigField("String", "SUPABASE_URL", "\"$supabaseUrl\"")
        buildConfigField("String", "SUPABASE_KEY", "\"$supabaseKey\"")

        val analyticsSigners = (findProperty("ANALYTICS_SIGNERS") as String?) ?: System.getenv("ANALYTICS_SIGNERS")
            ?: if (supabaseUrl == defaultSupabaseUrl) {
                listOf(
                    "1361a1abfbb2428b",
                    "a81bf1e053d77f4d",
                ).joinToString(",")
            } else ""
        buildConfigField("String", "ANALYTICS_SIGNERS", "\"$analyticsSigners\"")

        val defaultPlayIntegrityProject = "114115428236"
        val playIntegrityProject = (findProperty("PLAY_INTEGRITY_PROJECT") as String?)
            ?: System.getenv("PLAY_INTEGRITY_PROJECT")
            ?: if (supabaseUrl == defaultSupabaseUrl) defaultPlayIntegrityProject else ""
        buildConfigField("String", "PLAY_INTEGRITY_PROJECT", "\"${playIntegrityProject.trim()}\"")

        val judgeUrl = (findProperty("JUDGE_URL") as String?) ?: System.getenv("JUDGE_URL")
            ?: "https://codeassist-judge.vercel.app"
        buildConfigField("String", "JUDGE_URL", "\"$judgeUrl\"")

        val aiProxyUrl = (findProperty("AI_PROXY_URL") as String?) ?: System.getenv("AI_PROXY_URL") ?: DEFAULT_AI_PROXY_URL
        buildConfigField("String", "AI_PROXY_URL", "\"$aiProxyUrl\"")

        val storeMediaUrl = (findProperty("STORE_MEDIA_URL") as String?) ?: System.getenv("STORE_MEDIA_URL")
            ?: "https://codeassist-store-files.lucena-tyronscott.workers.dev"
        buildConfigField("String", "STORE_MEDIA_URL", "\"$storeMediaUrl\"")
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("android-jar-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("prebuilt-index-asset").get().asFile)
    sourceSets.getByName("debug").assets.srcDir(layout.buildDirectory.dir("kotlin-stdlib-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("kotlinc-resources-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("compose-runtime-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("compose-fonts-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("compose-strings-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("agent-ui-strings-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("vcs-ui-strings-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("layout-editor-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("compose-drawables-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("r8-dex-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("applog-runtime-asset").get().asFile)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("predexed-asset").get().asFile)
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("vm-spike-asset").get().asFile)
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("moshi-libs-asset").get().asFile)
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("lang/kotlin-syntax/testData"))
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("lang/lang-kotlin/parity"))

    signingConfigs {
        val keystoreProps = Properties().apply {
            val f = rootProject.file("keystore.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        fun signingValue(key: String, prop: String, env: String): String? =
            keystoreProps.getProperty(key) ?: (findProperty(prop) as String?) ?: System.getenv(env)

        val storePath = signingValue("storeFile", "RELEASE_STORE_FILE", "RELEASE_STORE_FILE")
        val storeFileResolved = storePath?.let { rootProject.file(it) }
        if (storeFileResolved != null && storeFileResolved.exists()) {
            create("release") {
                storeFile = storeFileResolved
                storePassword = signingValue("storePassword", "RELEASE_STORE_PASSWORD", "RELEASE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "RELEASE_KEY_ALIAS", "RELEASE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "RELEASE_KEY_PASSWORD", "RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = providers.gradleProperty("codeassist.r8").orNull != "false"
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        create("profile") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isProfileable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.RSA", "META-INF/*.SF", "META-INF/*.DSA",
                "META-INF/eclipse.inf", "META-INF/ECLIPSE_.*",
                "plugin.xml", "plugin.properties", "fragment.xml", "fragment.properties",
                "about.html", "about.ini", "about.properties", "about.mappings", "about_files/**",
                "systembundle.properties", "profile.list", "**/*.profile", ".api_description",
                "**/*.api_description", ".options", "OSGI-INF/**", "OSGI-OPT/**",
                "*.html", "modeling32.png", "eclipse32.png", "eclipse32.gif", "eclipse_lg.png",
                "notice.html", "epl-v10.html", "license.html",
                "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/LICENSE", "META-INF/LICENSE.txt",
                "META-INF/LICENSE.md", "META-INF/NOTICE", "META-INF/NOTICE.txt", "META-INF/NOTICE.md",
                "META-INF/DEPENDENCIES", "META-INF/*.txt",
                "com/android/tools/build/bundletool/archive/dex/**",
                "com/intellij/documentation/mdn/**",
                "com/sun/jna/aix-*/**", "com/sun/jna/darwin-*/**", "com/sun/jna/win32-*/**",
                "com/sun/jna/platform/win32/COM/tlb/imp/**",
                "org/bouncycastle/pqc/**",
            )
            pickFirsts += setOf(
                "META-INF/MANIFEST.MF",
                "**/*.kotlin_builtins",
                "**/*.kotlin_metadata",
            )
        }
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libaapt2.so", "**/libsandboxexec.so")
        }
        dex {
            useLegacyPackaging = false
        }
    }

    androidResources {
        noCompress += setOf("jar", "zip")
    }
}

// --- on-device native aapt2 ----------------------------------------------------------------------
val aapt2ReleaseTag = "v1.1.0"
val aapt2Source = "revanced-$aapt2ReleaseTag"
val aapt2Abis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")

val fetchAndroidBuildTools = tasks.register("fetchAndroidBuildTools") {
    description = "Download the ReVanced aapt2 prebuilt into src/main/jniLibs/<abi>/libaapt2.so."
    group = "build setup"
    val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs").asFile
    val source = aapt2Source
    val tag = aapt2ReleaseTag
    val abis = aapt2Abis
    doLast {
        for (abi in abis) {
            val abiDir = File(jniLibsDir, abi)
            val aapt2 = File(abiDir, "libaapt2.so")
            val marker = File(abiDir, ".aapt2-source")
            val upToDate = aapt2.exists() && aapt2.length() > 0L &&
                marker.takeIf { it.exists() }?.readText()?.trim() == source
            if (upToDate) continue
            abiDir.mkdirs()
            File(abiDir, "libaapt2.so").delete()
            File(abiDir, "libzipalign.so").delete()
            val url = "https://github.com/ReVanced/aapt2/releases/download/$tag/aapt2-$abi"
            logger.lifecycle("Fetching aapt2 ($abi) from $url")
            val tmp = File.createTempFile("aapt2-$abi", ".bin")
            try {
                URL(url).openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                val magic = tmp.inputStream().use { it.readNBytes(4) }
                val isElf = magic.size == 4 && magic[0] == 0x7F.toByte() &&
                    magic[1] == 'E'.code.toByte() && magic[2] == 'L'.code.toByte() && magic[3] == 'F'.code.toByte()
                if (!isElf || tmp.length() < 100_000L) {
                    throw GradleException("Downloaded aapt2 ($abi) is not an ELF binary (${tmp.length()} bytes from $url) — release layout changed?")
                }
                tmp.copyTo(aapt2, overwrite = true)
                aapt2.setExecutable(true)
                marker.writeText(source)
            } finally {
                tmp.delete()
            }
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(fetchAndroidBuildTools, stripAndroidJarAsset, generatePrebuiltIndexAsset, bundleKotlinStdlibAsset, bundleKotlincResourcesAsset, bundleComposeRuntimeAsset, bundleComposeFontsAsset, bundleComposeStringAsset, bundleAgentUiComposeStringAsset, bundleVcsUiComposeStringAsset, bundleLayoutEditorComposeAsset, bundleComposeDrawablesAsset, bundleR8DexAsset, bundleAppLogRuntimeAsset, predexKotlinStdlib, predexAppLogRuntime, bundleVmSpikeComposeRuntimeAsset, bundleVmSpikeMaterial3Asset, bundleVmStackAsset, bundleMoshiLibsAsset, bundleKspLibsAsset, bundleAwtFixtureAsset)
}

val bundleComposeStringAsset = tasks.register<Copy>("bundleComposeStringAsset") {
    description = "Stage the shared i18n compose-resource strings into the APK assets (Android packaging gap)."
    dependsOn(":ide-ui-resources:desktopProcessResources")
    from(project(":ide-ui-resources").layout.buildDirectory.dir("processedResources/desktop/main/composeResources/dev.ide.ui.generated.resources")) {
        include("values*/**/*.cvr")
        include("files/**")
    }
    into(layout.buildDirectory.dir("compose-strings-asset/composeResources/dev.ide.ui.generated.resources"))
}

val bundleAgentUiComposeStringAsset = tasks.register<Copy>("bundleAgentUiComposeStringAsset") {
    description = "Stage :agent-ui's i18n compose-resource strings into the APK assets (Android packaging gap)."
    dependsOn(":agent-ui:desktopProcessResources")
    from(project(":agent-ui").layout.buildDirectory.dir("processedResources/desktop/main/composeResources/dev.ide.agent.ui.generated.resources")) {
        include("values*/**/*.cvr")
    }
    into(layout.buildDirectory.dir("agent-ui-strings-asset/composeResources/dev.ide.agent.ui.generated.resources"))
}

val bundleVcsUiComposeStringAsset = tasks.register<Copy>("bundleVcsUiComposeStringAsset") {
    description = "Stage :vcs-ui's i18n compose-resource strings into the APK assets (Android packaging gap)."
    dependsOn(":vcs-ui:desktopProcessResources")
    from(project(":vcs-ui").layout.buildDirectory.dir("processedResources/desktop/main/composeResources/dev.ide.vcs.ui.generated.resources")) {
        include("values*/**/*.cvr")
    }
    into(layout.buildDirectory.dir("vcs-ui-strings-asset/composeResources/dev.ide.vcs.ui.generated.resources"))
}

val bundleLayoutEditorComposeAsset = tasks.register<Copy>("bundleLayoutEditorComposeAsset") {
    description = "Stage :layout-editor's compose-resource strings + fonts into the APK assets (Android packaging gap)."
    dependsOn(":layout-editor:desktopProcessResources")
    from(project(":layout-editor").layout.buildDirectory.dir("processedResources/desktop/main/composeResources/dev.ide.android.layouteditor.generated.resources")) {
        include("values*/**/*.cvr")
    }
    from(project(":layout-editor").file("src/commonMain/composeResources")) {
        include("font/*.ttf")
    }
    into(layout.buildDirectory.dir("layout-editor-asset/composeResources/dev.ide.android.layouteditor.generated.resources"))
}

val composeStringPackages: Map<String, String> = rootProject.subprojects
    .filter { it.file("src/commonMain/composeResources/values/strings.xml").exists() }
    .mapNotNull { module ->
        val script = module.file("build.gradle.kts").takeIf { it.exists() } ?: return@mapNotNull null
        val declared = Regex("packageOfResClass\\s*=\\s*\"([^\"]+)\"").find(script.readText())
        declared?.let { module.path to it.groupValues[1] }
    }
    .toMap()

tasks.matching { it.name.matches(Regex("merge(Debug|Profile|Release)Assets")) }.configureEach {
    val expected = composeStringPackages
    doLast {
        val merged = outputs.files.files.firstOrNull() ?: return@doLast
        val missing = expected.filterValues { pkg ->
            !File(merged, "composeResources/$pkg/values/strings.commonMain.cvr").exists()
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Compose string resources never reached the APK assets:")
                    missing.forEach { (module, pkg) -> appendLine("  $module -> composeResources/$pkg") }
                    append(
                        "Each Compose Multiplatform module with its own composeResources needs a staging Copy " +
                            "task here (see bundleVcsUiComposeStringAsset), an assets.srcDir for its output " +
                            "directory, and an entry in preBuild's dependsOn. Without one the module's UI " +
                            "throws MissingResourceException on device.",
                    )
                },
            )
        }
    }
}

configurations.configureEach {
    if (name.endsWith("RuntimeClasspath")) {
        exclude(group = "org.eclipse.jdt", module = "ecj")
        exclude(group = "org.eclipse.platform", module = "org.eclipse.core.runtime")
        exclude(group = "org.eclipse.platform", module = "org.eclipse.equinox.common")
        exclude(group = "org.jetbrains.intellij.deps.jna", module = "jna")
        exclude(group = "org.jetbrains.intellij.deps.jna", module = "jna-platform")
        exclude(group = "com.android.tools.build", module = "bundletool")
        exclude(group = "com.android.tools.build", module = "aapt2-proto")
        exclude(group = "com.google.protobuf", module = "protobuf-java")
        exclude(group = "com.google.protobuf", module = "protobuf-java-util")
    }
    resolutionStrategy.capabilitiesResolution.withCapability("com.google.guava:guava") {
        candidates.firstOrNull { "jre" in it.variantName }?.let { jre ->
            select(jre)
            because("guava JRE flavor: Predicate extends java.util.function.Predicate (dexed bundletool needs it on ART)")
        }
    }
}

dependencies {
    implementation(project(":ide-ui"))
    implementation(libs.androidx.profileinstaller)
    implementation("androidx.graphics:graphics-shapes:1.0.1")

    implementation(project(":ide-core")) {
        exclude(group = "org.eclipse.jdt", module = "ecj")
        exclude(group = "org.eclipse.platform", module = "org.eclipse.core.runtime")
        exclude(group = "org.eclipse.platform", module = "org.eclipse.equinox.common")
    }
    implementation(libs.eclipse.contenttype) { isTransitive = false }
    implementation(libs.eclipse.jobs) { isTransitive = false }
    implementation(project(":layout-preview-api"))
    implementation(project(":layout-preview-impl"))
    implementation(project(":android-support"))
    implementation(project(":analytics-impl"))
    implementation(project(":store-impl"))
    implementation(project(":platform-core"))
    implementation(project(":plugin-api"))
    implementation(project(":art-compat"))

    implementation(libs.kotlin.compose.compiler.plugin.ide) { isTransitive = false }
    implementation(libs.kotlin.serialization.compiler.plugin.ide) { isTransitive = false }
    implementation(libs.kotlin.parcelize.compiler.plugin.ide) { isTransitive = false }

    implementation(project(":build-engine"))
    implementation(project(":jvm-build"))

    implementation(libs.android.r8)
    implementation(libs.android.apksig)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.bundletool.dagger)
    implementation(libs.bundletool.jose4j)
    implementation(libs.bundletool.gson)

    implementation(libs.guava) {
        attributes {
            attribute(
                TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
                objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM),
            )
        }
    }

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.material3)
    implementation(compose.ui)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    implementation(libs.play.integrity)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.core)
    implementation(libs.androidx.work.runtime)
    implementation(libs.kotlinx.coroutines.core)

    implementation(project(":interp-core"))
    implementation(project(":interp-compose"))
    implementation(project(":jvm-interp"))
    implementation(project(":interp-impl"))
    implementation(project(":awt-toolkit"))

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(project(":jvm-interp"))
    androidTestImplementation(project(":agent-mcp"))
    androidTestCompileOnly(project(":kotlin-compiler-deps"))
    androidTestCompileOnly(project(":lang-kotlin"))
    androidTestCompileOnly(project(":lang-jdt"))
    androidTestCompileOnly(project(":project-model-impl"))
    androidTestCompileOnly(project(":deps-impl"))
    androidTestCompileOnly(project(":deps-api"))
    androidTestCompileOnly(project(":lang-java"))
    androidTestCompileOnly(project(":intellij-psi-host"))
    androidTestCompileOnly(project(":lang-ksp"))
    androidTestCompileOnly(libs.ksp.api)
    androidTestCompileOnly(libs.ksp.common.deps)
}
