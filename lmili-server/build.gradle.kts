import io.papermc.fill.model.BuildChannel
import io.papermc.paperweight.attribute.DevBundleOutput
import io.papermc.paperweight.core.util.coreExt
import io.papermc.paperweight.util.*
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
    // Mili - use the Riceear launcher (Hyacinthusclip fork) from libs/ instead of upstream paperclip.
    // The rebranded paperweight fork exposes this as `paperclip(...)` again; the old
    // `hyacinthusclip(...)` configuration no longer exists on the plugin.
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

    // Mili start - three layer patch chain: Folia -> LMili -> Mili
    // `lmili` is an intermediate fork. Its patches are vendored in this repository, so pin
    // every patch directory to the project tree explicitly: non-active forks get their
    // rootDirectory redirected under the paperweight upstreams cache by CoreTasks.
    val lmili = forks.register("lmili") {
        forks = folia
        serverPatchesDir.set(rootProject.layout.projectDirectory.dir("lmili-server/minecraft-patches"))
        upstream.patchRepo("paperServer") {
            upstreamRepo = folia.patchedRepo("paperServer")
            // Mili start - LMili has NO Paper-side changes: its paperServer patch
            // commit is empty and the whole diff vs Folia lives in the NMS tree.
            // The old `paper-patches/merged-v3` consolidated set targeted the
            // pre-LMili Folia baseline (all 5 fail to apply) and produced nothing.
            patchesDir = rootProject.layout.projectDirectory.dir("lmili-server/paper-patches-none")
            // Mili end
            outputDir = rootDirectory.dir("paper-server")
        }

        upstream.patchDir("foliaServer") {
            upstreamPath = "folia-server"
            excludes = setOf("src/minecraft", "paper-patches", "minecraft-patches", "build.gradle.kts", "build.gradle.kts.patch")
            patchesDir = rootProject.layout.projectDirectory.dir("lmili-server/folia-patches")
            outputDir = rootDirectory.dir("folia-server")
        }
    }

    // `mili` (active) carries only the Mili changes that LMili's consolidated patches do NOT
    // already provide (Leaves protocol stack, redstone/update-suppression fixes, Carpet compat,
    // fakeplayer, TPS i18n and a few MC 26.2 compile fixes).
    val mili = forks.register("mili") {
        forks = lmili
        // Mili start - NMS patches: LMili's consolidated patch set already carries the NMS
        // changes this fork needs (LMili absorbed 97 of Mili's 124 upstream patches). The
        // legacy `mili-server/minecraft-patches` set targets the Folia baseline and conflicts
        // with LMili, so point the minecraft patches at an empty directory instead of applying it.
        serverPatchesDir.set(rootProject.layout.projectDirectory.dir("mili-server/minecraft-patches-none"))
        // Mili end
        upstream.patchRepo("paperServer") {
            upstreamRepo = lmili.patchedRepo("paperServer")
            patchesDir = rootDirectory.dir("mili-server/paper-patches")
            outputDir = rootDirectory.dir("paper-server")
        }

        upstream.patchDir("foliaServer") {
            upstreamPath = "folia-server"
            excludes = setOf("src/minecraft", "paper-patches", "minecraft-patches", "build.gradle.kts", "build.gradle.kts.patch")
            patchesDir = rootDirectory.dir("mili-server/folia-patches")
            outputDir = rootDirectory.dir("folia-server")
        }
    }

    activeFork = mili
    // Mili end

    updatingMinecraft {
        // oldPaperCommit = "d4fe85375af18bfa88f44d7c1e6a61904ae550cc"
    }
}

// Mili - third layer wiring: the `mili` fork's foliaServer patch set takes its baseline from
// the repository produced by the intermediate `lmili` fork (upstreams/lmili/folia-server), so
// lmili's foliaServer patches must be applied before mili filters that directory.
afterEvaluate {
    // Mili start - the fork chain's bottom layer is Paper itself, but the patcher only manages a
    // single upstream (`folia`), so nothing clones Paper into `upstreams/paper`. That checkout is
    // required by `filterPaperServerFromPaper` as both its content baseline and its `.git`
    // template, so produce it here the same way the patcher produces `upstreams/folia`.
    val checkoutPaperRepo = tasks.register(
        "checkoutPaperRepo",
        io.papermc.paperweight.core.tasks.CheckoutRepo::class.java,
    ) {
        repoName.set("paper")
        url.set("https://github.com/PaperMC/Paper.git")
        ref.set(providers.gradleProperty("paperRef"))
        workDir.set(upstreamsDirectory())
    }
    // CoreTasks points `paper.rootDirectory` at a plain path, so every Paper-derived input
    // (paper-server patches, build-data, ...) would silently use the clone without a task
    // dependency. Re-bind it to the checkout's output so Gradle wires the producer chain.
    coreExt.paper.rootDirectory.set(checkoutPaperRepo.flatMap { it.outputDir })
    tasks.named(
        "filterPaperServerFromPaper",
        io.papermc.paperweight.core.tasks.FilterRepo::class.java,
    ) {
        dependsOn(checkoutPaperRepo)
    }
    // Mili end

    tasks.named(
        "filterFoliaServerFromLmili",
        io.papermc.paperweight.core.tasks.FilterRepo::class.java,
    ) {
        dependsOn("applyLmiliFoliaServerPatches")
        // Mili start - the LMili fork has no upstream checkout of its own: `upstreams/lmili`
        // only receives the output of `filterFoliaServerFromFolia`. That output is already a
        // Git repository (the previous filter copied a `.git` template into it), so copying
        // another template over `.git` would fail with FileAlreadyExistsException. Leave
        // `gitDir` unset: FilterRepo then reuses the `.git` carried by the input and simply
        // recreates the `base` tag over it.
        gitDir.unset()
        gitDir.unsetConvention()
        // Mili end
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
        java { srcDir("../mili-rust/src/main/java") } // Mili - Rust JNI bridge classes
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
    implementation(project(":lmili-api")) // LMili - parallel tick scheduler API
    implementation(project(":mili-api")) // Mili - Leaves bot/photographer/bytebuf/replay API
    runtimeOnly(project(":mili-rust")) // Mili - package Rust native libraries into the final jar
    // LMili start - Dependenices insert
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
    // LMili end
    implementation("ca.spottedleaf:leafpile:1.0.0")
    implementation("org.jline:jline-terminal-ffm:3.27.1") // use ffm on java 22+
    implementation("org.jline:jline-terminal-jni:3.27.1") // fall back to jni on java 21
    implementation("net.minecrell:terminalconsoleappender:1.3.0")
    implementation("net.kyori:adventure-text-serializer-ansi:5.2.0") // version from adventure-bom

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

    // bStats
    implementation("org.bstats:bstats-base:3.1.0")
}

// Pufferfish Start
tasks.withType<JavaCompile> {
    val compilerArgs = options.compilerArgs
    compilerArgs.add("--add-modules=jdk.incubator.vector")
}
// Pufferfish End

// LMili start - Hide unnecessary warnings
tasks.withType<JavaCompile> {
    val compilerArgs = options.compilerArgs
    compilerArgs.add("-Xlint:-module")
    compilerArgs.add("-Xlint:-removal")
    compilerArgs.add("-Xlint:-dep-ann")
}
// LMili end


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
            "Specification-Vendor" to "LMili",
            "Brand-Id" to "lmili:mili",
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
    // 修复：原 include("**/**TestSuite.class") 与仓库中全部测试类名（*Test）不匹配，
    // 导致 lmili-server 侧测试（MiliCoordinatorTest / PluginI18nTest 等）在 CI 永不执行
    // （server 端测试覆盖率为 0）。同时保留 *TestSuite 命名以兼容聚合套件用法。
    include("**/*Test.class", "**/*TestSuite.class")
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
    jvmArgs(
        "-Xms512M",
        "-Xmx2G",
        "-XX:+UseSerialGC",
        // Allow plugins (e.g. spark) and our own backend to reflect into JDK internals
        "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
    )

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

fill {
    project("lmili")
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
