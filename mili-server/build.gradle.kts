import io.papermc.fill.model.BuildChannel
import io.papermc.paperweight.attribute.DevBundleOutput
import io.papermc.paperweight.util.*
import java.nio.file.FileSystems
import java.nio.file.Files
import java.time.Instant

plugins {
    `java-library`
    `maven-publish`
    idea
    kotlin("jvm") version "2.3.21"
    id("io.papermc.paperweight.core")
    id("io.papermc.fill.gradle") version "1.0.12"
}

kotlin {
    jvmToolchain(25)
}

val paperMavenPublicUrl = "https://repo.papermc.io/repository/maven-public/"

dependencies {
    mache("io.papermc:mache:26.2+build.1")
    // Mili - use the Riceear launcher (Hyacinthusclip fork) from libs/ instead of upstream paperclip
    paperclip(files(rootProject.layout.projectDirectory.file("libs/riceear.jar")))
}

paperweight {
    minecraftVersion = providers.gradleProperty("mcVersion")
    filterPatches = false
    gitFilePatches = false

    val folia = forks.register("folia") {
        rootDirectory = upstreamsDirectory().map { it.dir("folia") }
        upstream.patchDir("paperServer") {
            upstreamPath = "paper-server"
            excludes = setOf("src/minecraft", "patches", "build.gradle.kts")
            patchesDir = rootDirectory.dir("folia-server/paper-patches")
            outputDir = rootDirectory.dir("paper-server")
        }
    }

    val mili = forks.register("mili") {
        forks = folia
        upstream.patchRepo("paperServer") {
            upstreamRepo = folia.patchedRepo("paperServer")
            patchesDir = rootDirectory.dir("mili-server/paper-patches")
            outputDir = rootDirectory.dir("paper-server")
        }

        upstream.patchDir("foliaServer") {
            upstreamPath = "folia-server"
            excludes = setOf("src/minecraft", "paper-patches", "minecraft-patches", "build.gradle.kts", "build.gradle.kts.patch", "build.gradle.kts.empty.patch")
            // Mili start - do NOT point this at mili-server/minecraft-patches.
            //
            // The fork already applies that directory: paperweight derives a "minecraft" patchDir
            // for the fork, which is what applies this patch set (its task is the one that prints
            // "Applying: Rebrand to Luminol ...") and why the results end up in
            // mili-server/src/minecraft/java.
            //
            // Registering the same directory here applied the whole series a second time, and the
            // second pass cannot succeed: by then an earlier patch had already rewritten one of
            // patch 0001's context lines - 0056 (force-disable spark) turns
            //   this.server.spark.enableEarlyIfRequested(); // Paper - spark
            // into
            //   if (false) this.server.spark.enableEarlyIfRequested(); // Paper - spark // Luminol ...
            // so 0001's hunk no longer matched, and the 3-way fallback had no pre-image blob to
            // work with, aborting with "Repository lacks necessary blobs to fall back on 3-way
            // merge".
            //
            // This stage is therefore deliberately inert. The CI verifies right after
            // applyAllPatches that the hooks really did reach the generated sources, so if that
            // ever stops being true the build fails loudly instead of silently shipping a jar
            // without them.
            patchesDir = rootDirectory.dir("mili-server/folia-patches")
            // Mili end
            outputDir = rootDirectory.dir("folia-server")
        }
    }

    activeFork = mili

    updatingMinecraft {
        // oldPaperCommit = "d4fe85375af18bfa88f44d7c1e6a61904ae550cc"
    }
}

tasks.generateDevelopmentBundle {
    libraryRepositories.addAll(
        "https://repo.maven.apache.org/maven2/",
        paperMavenPublicUrl,
    )
}

abstract class Services {
    @get:Inject
    abstract val archiveOperations: ArchiveOperations
}
val services = objects.newInstance<Services>()

if (project.providers.gradleProperty("publishDevBundle").isPresent) {
    val devBundleComponent = publishing.softwareComponentFactory.adhoc("devBundle")
    components.add(devBundleComponent)

    val devBundle = configurations.consumable("devBundle") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.ZIP))
        outgoing.artifact(tasks.generateDevelopmentBundle.flatMap { it.devBundleFile })
    }
    devBundleComponent.addVariantsFromConfiguration(devBundle) {}

    val runtime = configurations.consumable("serverRuntimeClasspath") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.SERVER_DEPENDENCIES))
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        extendsFrom(configurations.runtimeClasspath.get())
    }
    devBundleComponent.addVariantsFromConfiguration(runtime) {
        mapToMavenScope("runtime")
    }

    val compile = configurations.consumable("serverCompileClasspath") {
        attributes.attribute(DevBundleOutput.ATTRIBUTE, objects.named(DevBundleOutput.SERVER_DEPENDENCIES))
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        extendsFrom(configurations.compileClasspath.get())
    }
    devBundleComponent.addVariantsFromConfiguration(compile) {
        mapToMavenScope("compile")
    }

    tasks.withType(GenerateMavenPom::class).configureEach {
        doLast {
            val text = destination.readText()
            // Remove dependencies from pom, dev bundle is designed for gradle module metadata consumers
            destination.writeText(
                text.substringBefore("<dependencies>") + text.substringAfter("</dependencies>")
            )
        }
    }

    publishing {
        publications.create<MavenPublication>("devBundle") {
            artifactId = "dev-bundle"
            from(devBundleComponent)
        }
    }
}

sourceSets {
    main {
        java { srcDir("../paper-server/src/main/java"); srcDir("../paper-server/src/generated/java") }
        resources { srcDir("../paper-server/src/main/resources") }
        java { srcDir("../folia-server/src/main/java") }
        resources { srcDir("../folia-server/src/main/resources") }
        java { srcDir("../mili-rust/src/main/java") } // Mili - Rust bridge (TomlConfigData, RustBridge)
        java { srcDir("src/main/java") }
        resources { srcDir("src/main/resources") }
    }
    test {
        java { srcDir("../paper-server/src/test/java") }
        resources { srcDir("../paper-server/src/test/resources") }
        java { srcDir("../folia-server/src/test/java") }
        resources { srcDir("../folia-server/src/test/resources") }
    }
}
val log4jPlugins = sourceSets.create("log4jPlugins") {
    java { srcDir("../paper-server/src/log4jPlugins/java") }
}
configurations.named(log4jPlugins.compileClasspathConfigurationName) {
    extendsFrom(configurations.compileClasspath.get())
}
val alsoShade: Configuration by configurations.creating

val runtimeConfiguration by configurations.consumable("runtimeConfiguration") {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    extendsFrom(configurations.getByName(sourceSets.main.get().runtimeElementsConfigurationName))
}

// Configure mockito agent that is needed in newer java versions
val mockitoAgent = configurations.register("mockitoAgent")
abstract class MockitoAgentProvider : CommandLineArgumentProvider {
    @get:CompileClasspath
    abstract val fileCollection: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> {
        return listOf("-javaagent:" + fileCollection.files.single().absolutePath)
    }
}

dependencies {
    implementation(project(":mili-api")) // Mili
    runtimeOnly(project(":mili-rust")) // Mili - package Rust native libraries (rust/*.dll|so|dylib) into the final jar
    // Luminol start - Dependenices insert
    implementation("net.objecthunter:exp4j:0.4.8")
    implementation("io.netty:netty-all:4.2.15.Final") // used for io_uring
    implementation("com.electronwill.night-config:toml:3.8.3") // Night config
    implementation("com.github.luben:zstd-jni:1.5.4-1")
    implementation("net.openhft:zero-allocation-hashing:0.16")
    implementation("io.github.classgraph:classgraph:4.8.158")
    implementation("net.openhft:affinity:3.23.3")
    // Leaves start - leaves plugin
    implementation("org.spongepowered:configurate-gson:4.2.0-SNAPSHOT") {
        exclude(group = "com.google.code.gson", module = "gson")
        exclude(group = "com.google.guava", module = "guava")
    }
    // Leaves end - leaves plugin
    // Luminol end
    implementation("ca.spottedleaf:leafpile:1.0.0")
    implementation("org.jline:jline-terminal-ffm:3.27.1") // use ffm on java 22+
    implementation("org.jline:jline-terminal-jni:3.27.1") // fall back to jni on java 21
    implementation("net.minecrell:terminalconsoleappender:1.3.0")
    implementation("net.kyori:adventure-text-serializer-ansi")

    /*
      Required to add the missing Log4j2Plugins.dat file from log4j-core
      which has been removed by Mojang. Without it, log4j has to classload
      all its classes to check if they are plugins.
      Scanning takes about 1-2 seconds so adding this speeds up the server start.
     */
    implementation("org.apache.logging.log4j:log4j-core:2.26.0")
    log4jPlugins.annotationProcessorConfigurationName("org.apache.logging.log4j:log4j-core:2.26.0") // Needed to generate meta for our Log4j plugins
    runtimeOnly(log4jPlugins.output)
    alsoShade(log4jPlugins.output)

    implementation("com.velocitypowered:velocity-native:3.4.0-SNAPSHOT") { // VelocityNT ReastLib
        isTransitive = false
    }
    implementation("io.netty:netty-codec-haproxy:4.2.16.Final") // Add support for proxy protocol
    implementation("org.apache.logging.log4j:log4j-iostreams:2.26.0")
    implementation("org.ow2.asm:asm-commons:9.9.1")
    implementation("org.spongepowered:configurate-yaml:4.2.0")

    // Deps that were previously in the API but have now been moved here for backwards compat, eventually to be removed
    runtimeOnly("commons-lang:commons-lang:2.6")
    runtimeOnly("org.xerial:sqlite-jdbc:3.49.1.0")
    runtimeOnly("com.mysql:mysql-connector-j:9.2.0")
    runtimeOnly("com.lmax:disruptor:3.4.4")
    implementation("com.googlecode.json-simple:json-simple:1.1.1") { // change to runtimeOnly once Timings is removed
        isTransitive = false // includes junit
    }

    testImplementation("io.github.classgraph:classgraph:4.8.184") // For mob goal test
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testImplementation("org.junit.platform:junit-platform-suite-engine:6.0.3")
    testImplementation("org.hamcrest:hamcrest:2.2")
    testImplementation("org.mockito:mockito-core:5.22.0")
    mockitoAgent("org.mockito:mockito-core:5.22.0") { isTransitive = false } // Configure mockito agent that is needed in newer java versions
    testImplementation("org.ow2.asm:asm-tree:9.9.1")
    testImplementation("org.junit-pioneer:junit-pioneer:2.3.0") // CartesianTest

    // Spark
    implementation("me.lucko:spark-api:0.1-20240720.200737-2")
    implementation("me.lucko:spark-paper:1.10.152")
}

// Pufferfish Start
tasks.withType<JavaCompile> {
    val compilerArgs = options.compilerArgs
    compilerArgs.add("--add-modules=jdk.incubator.vector")
}
// Pufferfish End

// Luminol start - Hide unnecessary warnings
tasks.withType<JavaCompile> {
    val compilerArgs = options.compilerArgs
    compilerArgs.add("-Xlint:-module")
    compilerArgs.add("-Xlint:-removal")
    compilerArgs.add("-Xlint:-dep-ann")
}
// Luminol end


tasks.jar {
    manifest {
        val git = Git(rootProject.layout.projectDirectory.path)
        val mcVersion = rootProject.providers.gradleProperty("mcVersion").get()
        val build = System.getenv("BUILD_NUMBER") ?: null
        val buildTime = Instant.now() // Always use current as build time
        val gitHash = git.exec(providers, "rev-parse", "--short=7", "HEAD").get().trim()
        val implementationVersion = "$mcVersion-${build ?: "DEV"}-$gitHash"
        val date = git.exec(providers, "show", "-s", "--format=%ci", gitHash).get().trim()
        val gitBranch = git.exec(providers, "rev-parse", "--abbrev-ref", "HEAD").get().trim()
        attributes(
            "Main-Class" to "org.bukkit.craftbukkit.Main",
            "Implementation-Title" to "Mili",
            "Implementation-Version" to implementationVersion,
            "Implementation-Vendor" to date,
            "Specification-Title" to "Mili",
            "Specification-Version" to project.version,
            "Specification-Vendor" to "LuminolMC org",
            "Brand-Id" to "luminolmc:mili",
            "Brand-Name" to "Mili",
            "Build-Number" to (build ?: ""),
            "Build-Time" to buildTime.toString(),
            "Git-Branch" to gitBranch,
            "Git-Commit" to gitHash,
        )
        for (tld in setOf("net", "com", "org")) {
            attributes("$tld/bukkit", "Sealed" to true)
        }
    }
}

// Compile tests with -parameters for better junit parameterized test names
tasks.compileTestJava {
    options.compilerArgs.add("-parameters")
}

tasks.named<JavaCompile>(log4jPlugins.compileJavaTaskName) {
    options.compilerArgs.addAll(
        listOf(
            "-Alog4j.graalvm.groupId=${project.group}",
            "-Alog4j.graalvm.artifactId=${project.name}"
        )
    )
}

// Bump compile tasks to 1GB memory to avoid OOMs
tasks.withType<JavaCompile>().configureEach {
    options.forkOptions.memoryMaximumSize = "1G"
}

// Mili - multiple resource source sets (paper-server/folia-server/mili) may contain
// files with the same name (e.g. mili.properties); let the later source set win
tasks.withType<ProcessResources>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    // Mili start - substitute the bstats_plugin_id placeholder in mili.properties at build time
    // CI passes -PbstatsPluginId (secrets.BSTATS_PLUGIN_ID); missing/blank falls back to 0 (bStats disabled)
    val bstatsPluginId = providers.gradleProperty("bstatsPluginId").getOrElse("0").trim().ifEmpty { "0" }
    filesMatching("**/mili.properties") {
        expand("bstats_plugin_id" to bstatsPluginId)
    }
    // Mili end
}

val scanJarForBadCalls by tasks.registering(io.papermc.paperweight.tasks.ScanJarForBadCalls::class) {
    badAnnotations.add("Lio/papermc/paper/annotation/DoNotUse;")
    jarToScan.set(tasks.jar.flatMap { it.archiveFile })
    classpath.from(configurations.compileClasspath)
}
tasks.check {
    dependsOn(scanJarForBadCalls)
}

// Use TCA for console improvements
tasks.jar {
    val archiveOperations = services.archiveOperations
    from(alsoShade.elements.map {
        it.map { f ->
            if (f.asFile.isFile) {
                archiveOperations.zipTree(f.asFile)
            } else {
                f.asFile
            }
        }
    })
}

tasks.test {
    // Paper upstream suites plus Mili's own unit tests (src/test/java), which must not be
    // silently skipped just because they are not part of a TestSuite.
    include("**/**TestSuite.class")
    include("fun/bm/mili/**/*Test.class")
    workingDir = temporaryDir
    useJUnitPlatform {
        forkEvery = 1
        excludeTags("Slow")
    }

    // Configure mockito agent that is needed in newer java versions
    val provider = objects.newInstance<MockitoAgentProvider>()
    provider.fileCollection.from(mockitoAgent)
    jvmArgumentProviders.add(provider)
}

val generatedDir: java.nio.file.Path = layout.projectDirectory.dir("src/generated/java").asFile.toPath()
idea {
    module {
        generatedSourceDirs.add(generatedDir.toFile())
    }
}
sourceSets {
    main {
        java {
            srcDir(generatedDir)
        }
    }
}

fun TaskContainer.registerRunTask(
    name: String,
    block: JavaExec.() -> Unit
): TaskProvider<JavaExec> = register<JavaExec>(name) {
    group = "runs"
    mainClass.set("org.bukkit.craftbukkit.Main")
    standardInput = System.`in`
    workingDir = rootProject.layout.projectDirectory
        .dir(providers.gradleProperty("paper.runWorkDir").getOrElse("run"))
        .asFile
    javaLauncher.set(project.javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(25))
        // TODO - JB runtime 25 has issues with spark rn
        // vendor.set(JvmVendorSpec.JETBRAINS)
    })
    jvmArgs("-XX:+AllowEnhancedClassRedefinition")

    if (rootProject.childProjects["test-plugin"] != null) {
        val testPluginJar = rootProject.project(":test-plugin").tasks.jar.flatMap { it.archiveFile }
        inputs.file(testPluginJar)
        args("-add-plugin=${testPluginJar.get().asFile.absolutePath}")
    }

    args("--nogui")
    systemProperty("net.kyori.adventure.text.warnWhenLegacyFormattingDetected", true)
    if (providers.gradleProperty("paper.runDisableWatchdog").getOrElse("false") == "true") {
        systemProperty("disable.watchdog", true)
    }
    systemProperty("io.papermc.paper.suppress.sout.nags", true)
    systemProperty("paper.maxChatCommandInputSize", 32767)
    systemProperty("paper.disableMigrationDelay", true)
    systemProperty("paper.updatingMinecraft", providers.gradleProperty("updatingMinecraft").getOrElse("false").toBoolean())

    val memoryGb = providers.gradleProperty("paper.runMemoryGb").getOrElse("2")
    minHeapSize = "${memoryGb}G"
    maxHeapSize = "${memoryGb}G"

    doFirst {
        workingDir.mkdirs()
    }

    block(this)
}

tasks.registerRunTask("runServer") {
    description = "Spin up a test server from the Mojang mapped server jar"
    classpath(tasks.jar)
    classpath(configurations.runtimeClasspath)
}

tasks.registerRunTask("runDevServer") {
    description = "Spin up a test server without assembling a jar"
    classpath(sourceSets.main.map { it.runtimeClasspath })
}

tasks.registerRunTask("runBundler") {
    description = "Spin up a test server from the Mojang mapped bundler jar"
    classpath(tasks.createBundlerJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}
tasks.registerRunTask("runPaperclip") {
    description = "Spin up a test server from the Mojang mapped Paperclip jar"
    classpath(tasks.createPaperclipJar.flatMap { it.outputZip })
    mainClass.set(null as String?)
}

// Mili start - fix: inject META-INF/download-context-cn into the paperclip jar
//
// Riceear 3.0.x resolves the vanilla download context by country: users whose IP
// resolves to China/CN/PRC probe META-INF/download-context-cn FIRST. The launcher's
// fallback to the default download-context only runs on IOException, but
// Util.readResourceText returns null (instead of throwing) when a resource is
// missing, so a missing -cn file surfaces as
//   IllegalArgumentException("patches.list file found without a corresponding
//   original-url file")
// at Riceear.setupClasspath for mainland users (patches.list is present, the
// download context is not). Mili operates no CN mirror yet, so ship the same
// official piston-data context under both names.
val injectCnDownloadContext by tasks.registering {
    group = "bundling"
    description = "Add META-INF/download-context-cn (copy of download-context) to the paperclip jar"
    val paperclipJar = tasks.named<io.papermc.paperweight.tasks.CreatePaperclipJar>("createPaperclipJar").flatMap { it.outputZip }
    inputs.file(paperclipJar)
    outputs.file(paperclipJar)
    doLast {
        val jarPath = paperclipJar.get().asFile.toPath()
        FileSystems.newFileSystem(jarPath, emptyMap<String, String>()).use { fs ->
            val metaInf = fs.getPath("/META-INF")
            val base = metaInf.resolve("download-context")
            val cn = metaInf.resolve("download-context-cn")
            if (Files.exists(base) && !Files.exists(cn)) {
                Files.copy(base, cn)
            }
        }
    }
}
tasks.named("createPaperclipJar") {
    finalizedBy(injectCnDownloadContext)
}

// Mili start - fix: ship bumped libraries instead of bsdiff patches
//
// The fork's CreatePaperclipJar turns every dependency bump (vanilla pin ->
// Mili pin, e.g. jna 5.17.0 -> 5.19.1) into a bsdiff patch stored under
// META-INF/libraries/<newVersion>/... and DELETES the full jar from the
// paperclip. Resolving those entries then depends entirely on launcher
// behavior: Riceear builds older than 2741279f0 (2026-09-14) resolved the
// patch data against the vanilla bundler filesystem, where those files never
// exist, so first launches crashed with NoSuchFileException naming the
// new-version path (issue #30). Bundling the bumped jars instead makes
// library resolution a plain jar-internal load on every launcher generation,
// at the cost of roughly 10 MB in the paperclip jar.
val emptyLibraryChanges = layout.buildDirectory.file("tmp/empty-library-changes.json")
val neutralizeLibraryPatches by tasks.registering {
    group = "bundling"
    description = "Emit an empty library-changes list so bumped libraries are bundled, not patched"
    outputs.file(emptyLibraryChanges)
    doLast {
        emptyLibraryChanges.get().asFile.apply { parentFile.mkdirs() }.writeText("[]")
    }
}
tasks.named<io.papermc.paperweight.tasks.CreatePaperclipJar>("createPaperclipJar") {
    libraryChangesJson.set(emptyLibraryChanges)
    dependsOn(neutralizeLibraryPatches)
}
// Mili end

fill {
    project("mili")
    versionFamily(paperweight.minecraftVersion.map { it.split(".", "-").takeWhile { part -> part.toIntOrNull() != null }.take(2).joinToString(".") })
    version(paperweight.minecraftVersion)

    build {
        channel = providers.gradleProperty("channel").map { BuildChannel.valueOf(it.uppercase()) }

        downloads {
            register("server:default") {
                file = tasks.createPaperclipJar.flatMap { it.outputZip }
                nameResolver.set { project, _, version, build -> "$project-$version-$build.jar" }
            }
        }
    }
}
