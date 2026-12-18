pluginManagement {
    val weightVersion: String by settings

    repositories {
        gradlePluginPortal()
        mavenLocal()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.menthamc.org/repository/maven-public/")
    }

    plugins {
        // Milihyacinthus (paperweight fork) has been rebranded to the vanilla
        // io.papermc.paperweight plugin ids as of commit 5418e3d
        id("io.papermc.paperweight.patcher") version weightVersion
        id("io.papermc.paperweight.core") version weightVersion
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "mili"

include("lmili-api")
include("lmili-server")
// Mili start - restored Mili-only modules layered on top of the LMili base
include("mili-api")
include("mili-rust")
// Mili end
include(":lmili-api-dev:example:LMiliTestPlugin")
project(":lmili-api-dev:example:LMiliTestPlugin").projectDir = file("lmili-api-dev/example/LMiliTestPlugin")
