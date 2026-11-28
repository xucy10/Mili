import com.vanniktech.maven.publish.SonatypeHost
import paper.libs.com.google.gson.Gson

plugins {
    `java-library`
    id("com.vanniktech.maven.publish") version "0.30.0"
    signing
    idea
}

java {
    withSourcesJar()
    // Note: withJavadocJar() is omitted because vanniktech maven-publish plugin creates its own javadoc jar (mavenPlainJavadocJar)
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

val annotationsVersion = "26.0.2"
val adventureVersion = "5.2.0"
val bungeeCordChatVersion = "1.21-R0.2-deprecated+build.21"
val slf4jVersion = "2.0.17"
val log4jVersion = "2.26.0"

val apiAndDocs: Configuration by configurations.creating
configurations.api {
    extendsFrom(apiAndDocs)
}
val javadocSourcepath: Configuration by configurations.creating {
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.DOCUMENTATION))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType.SOURCES))
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    }
}

// Configure mockito agent that is needed in newer Java versions
val mockitoAgent = configurations.register("mockitoAgent")
abstract class MockitoAgentProvider : CommandLineArgumentProvider {
    @get:CompileClasspath
    abstract val fileCollection: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> {
        return listOf("-javaagent:" + fileCollection.files.single().absolutePath)
    }
}

dependencies {
    // api dependencies are listed transitively to API consumers
    api("com.google.guava:guava:33.6.0-jre")
    api("com.google.code.gson:gson:2.14.0")
    api("org.yaml:snakeyaml:2.2")
    api("org.joml:joml:1.10.8") {
        isTransitive = false // https://github.com/JOML-CI/JOML/issues/352
    }
    api("it.unimi.dsi:fastutil:8.5.18")
    api("org.apache.logging.log4j:log4j-api:$log4jVersion")
    api("org.slf4j:slf4j-api:$slf4jVersion")
    api("com.mojang:brigadier:1.3.10")
    api("io.sentry:sentry:8.0.0-rc.2") // Pufferfish

    // Deprecate bungeecord-chat in favor of adventure
    api("net.md-5:bungeecord-chat:$bungeeCordChatVersion") {
        exclude("com.google.guava", "guava")
    }

    apiAndDocs(platform("net.kyori:adventure-bom:$adventureVersion"))
    apiAndDocs("net.kyori:adventure-api")
    apiAndDocs("net.kyori:adventure-key")
    apiAndDocs("net.kyori:adventure-text-minimessage")
    apiAndDocs("net.kyori:adventure-text-serializer-gson")
    apiAndDocs("net.kyori:adventure-text-serializer-legacy")
    apiAndDocs("net.kyori:adventure-text-serializer-plain")
    apiAndDocs("net.kyori:adventure-text-logger-slf4j")

    api("org.apache.maven:maven-resolver-provider:3.9.6") // make API dependency for Paper Plugins
    implementation("org.apache.maven.resolver:maven-resolver-connector-basic:1.9.18")
    implementation("org.apache.maven.resolver:maven-resolver-transport-http:1.9.18")

    // Annotations - Slowly migrate to jspecify
    val annotations = "org.jetbrains:annotations:$annotationsVersion"
    compileOnly(annotations)
    testCompileOnly(annotations)
    javadocSourcepath(annotations) // For adventure-api module requirements

    val checkerQual = "org.checkerframework:checker-qual:3.49.2"
    compileOnlyApi(checkerQual)
    testCompileOnly(checkerQual)

    apiAndDocs("org.jspecify:jspecify:1.0.0")

    // Test dependencies
    testImplementation("org.apache.commons:commons-lang3:3.20.0")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testImplementation("org.hamcrest:hamcrest:2.2")
    testImplementation("org.mockito:mockito-core:5.22.0")
    testImplementation("org.ow2.asm:asm-tree:9.9.1")
    mockitoAgent("org.mockito:mockito-core:5.22.0") { isTransitive = false } // configure mockito agent that is needed in newer java versions
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
}

val generatedDir: java.nio.file.Path = rootProject.layout.projectDirectory.dir("paper-api/src/generated/java").asFile.toPath()
idea {
    module {
        generatedSourceDirs.add(generatedDir.toFile())
    }
}
sourceSets {
    main {
        java {
            srcDir(generatedDir)
            srcDir(file("../paper-api/src/main/java"))
            srcDir(file("../folia-api/src/main/java"))
            // Mili - the Leaves API patches applied to paper-api reference types that live in
            // the sibling modules: region API events (Tick regions api patch) and the Leaves
            // fakeplayer stack (fakeplayer api patch). Pull in only those subtrees so the
            // classes lmili-api already ships itself are not duplicated.
            srcDir(file("../luminol-api/src/main/java/me"))
            srcDir(file("../mili-api/src/main/java/org/leavesmc/leaves/entity/bot"))
            srcDir(file("../mili-api/src/main/java/org/leavesmc/leaves/event/bot"))
        }
        resources {
            srcDir(file("../paper-api/src/main/resources"))
            srcDir(file("../folia-api/src/main/resources"))
        }
    }
    test {
        java {
            srcDir(file("../paper-api/src/test/java"))
            srcDir(file("../folia-api/src/test/java"))
        }
        resources {
            srcDir(file("../paper-api/src/test/resources"))
            srcDir(file("../folia-api/src/test/resources"))
        }
    }
}

val outgoingVariants = arrayOf("runtimeElements", "apiElements", "sourcesElements")
val mainCapability = "${project.group}:${project.name}:${project.version}"
configurations {
    val outgoing = outgoingVariants.map { named(it) }
    for (config in outgoing) {
        config {
            attributes {
                attribute(io.papermc.paperweight.util.mainCapabilityAttribute, mainCapability)
            }
            outgoing {
                capability(mainCapability)
                // Paper-MojangAPI has been merged into Paper-API
                capability("io.papermc.paper:paper-mojangapi:${project.version}")
                capability("com.destroystokyo.paper:paper-mojangapi:${project.version}")
                // Conflict with old coordinates
                capability("com.destroystokyo.paper:paper-api:${project.version}")
                capability("org.spigotmc:spigot-api:${project.version}")
                capability("org.bukkit:bukkit:${project.version}")
            }
        }
    }
}

mavenPublishing {
    // Publish to the new Central Publishing Portal (OSSRH was retired on 2025-06-30)
    publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    signAllPublications()

    // Central Portal (and Maven Central) does not support -SNAPSHOT versions, use release version
    val releaseVersion = project.version.toString().replace("-SNAPSHOT", "")
    coordinates("io.github.xucy10", "lmili-api", releaseVersion)

    // Maven Central required POM metadata
    pom {
        name.set("LMili API")
        description.set("Mili Minecraft Server API - A Folia/Paper fork with parallel tick scheduling")
        url.set("https://github.com/MiliMCL/LMili")

        licenses {
            license {
                name.set("GNU Lesser General Public License v3.0")
                url.set("https://www.gnu.org/licenses/lgpl-3.0.html")
            }
        }

        developers {
            developer {
                id.set("mili")
                name.set("MiliMC")
                url.set("https://github.com/MiliMCL")
            }
        }

        scm {
            connection.set("scm:git:git://github.com/MiliMCL/LMili.git")
            developerConnection.set("scm:git:ssh://github.com:MiliMCL/LMili.git")
            url.set("https://github.com/MiliMCL/LMili")
        }
    }
}

signing {
    val signingKey = System.getenv("ORG_GRADLE_PROJECT_signingKey")
    val signingPassword = System.getenv("ORG_GRADLE_PROJECT_signingPassword")
    useInMemoryPgpKeys(signingKey, signingPassword)
}

abstract class GenerateApiVersioningFile : DefaultTask() {
    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @get:Input
    abstract val projectVersion: Property<String>

    @get:Input
    abstract val apiVersion: Property<String>

    @TaskAction
    fun generate() {
        val file = outputFile.get().asFile
        file.parentFile.mkdirs()
        val map = mapOf(
            "version" to projectVersion.get(),
            "currentApiVersion" to apiVersion.get()
        )
        file.writeText(Gson().toJson(map))
    }
}

val generateApiVersioningFile = tasks.register<GenerateApiVersioningFile>("generateApiVersioningFile") {
    outputFile.set(layout.buildDirectory.file("apiVersioning.json"))
    projectVersion.set(project.version.toString())
    apiVersion.set(rootProject.providers.gradleProperty("apiVersion"))
}

tasks.jar {
    from(generateApiVersioningFile.flatMap { it.outputFile })
    manifest {
        attributes(
            "Automatic-Module-Name" to "org.bukkit"
        )
    }
}

abstract class Services {
    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations
}
val services = objects.newInstance<Services>()

tasks.withType<Javadoc>().configureEach {
    val options = options as StandardJavadocDocletOptions
    options.overview = "../paper-api/src/main/javadoc/overview.html"
    options.use()
    options.isDocFilesSubDirs = true
    options.links(
        "https://guava.dev/releases/33.6.0-jre/api/docs/",
        "https://www.javadocs.dev/org.yaml/snakeyaml/2.2/",
        "https://www.javadocs.dev/org.jetbrains/annotations/$annotationsVersion/",
        "https://www.javadocs.dev/org.joml/joml/1.10.8/",
        "https://www.javadocs.dev/com.google.code.gson/gson/2.14.0",
        "https://jspecify.dev/docs/api/",
        "https://jd.papermc.io/adventure/$adventureVersion/",
        "https://www.javadocs.dev/org.slf4j/slf4j-api/$slf4jVersion/",
        "https://logging.apache.org/log4j/2.x/javadoc/log4j-api/",
        "https://www.javadocs.dev/org.apache.maven.resolver/maven-resolver-api/1.7.3",
    )
    options.tags("apiNote:a:API Note:")

    inputs.files(javadocSourcepath).ignoreEmptyDirectories().withPropertyName(javadocSourcepath.name + "-configuration")
    val javadocSourcepathElements = javadocSourcepath.elements
    doFirst {
        options.addStringOption(
            "sourcepath",
            javadocSourcepathElements.get().map { it.asFile }.joinToString(separator = File.pathSeparator, transform = File::getPath)
        )
    }

    // Add jdk.incubator.vector module for SIMD classes (Pufferfish)
    // Use reflection to access jFlags for standard javadoc options (addStringOption only adds doclet options with single dash)
    val jFlagsField = options::class.java.superclass.getDeclaredField("jFlags")
    jFlagsField.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    val jFlags = jFlagsField.get(options) as MutableList<String>
    jFlags.add("--add-modules")
    jFlags.add("jdk.incubator.vector")

    // workaround for https://github.com/gradle/gradle/issues/4046
    inputs.dir("../paper-api/src/main/javadoc").withPropertyName("javadoc-sourceset")
    val fsOps = services.fileSystemOperations
    doLast {
        fsOps.copy {
            from("../paper-api/src/main/javadoc") {
                include("**/doc-files/**")
            }
            into("build/docs/javadoc")
        }
    }
}

tasks.test {
    useJUnitPlatform()

    // configure mockito agent that is needed in newer java versions
    val provider = objects.newInstance<MockitoAgentProvider>()
    provider.fileCollection.from(mockitoAgent)
    jvmArgumentProviders.add(provider)
}

// Compile tests with -parameters for better junit parameterized test names
tasks.compileTestJava {
    options.compilerArgs.add("-parameters")
}

val scanJarForBadCalls by tasks.registering(io.papermc.paperweight.tasks.ScanJarForBadCalls::class) {
    badAnnotations.add("Lio/papermc/paper/annotation/DoNotUse;")
    jarToScan.set(tasks.jar.flatMap { it.archiveFile })
    classpath.from(configurations.compileClasspath)
}
tasks.check {
    dependsOn(scanJarForBadCalls)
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