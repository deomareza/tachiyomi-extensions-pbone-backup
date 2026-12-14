buildscript {
    repositories {
        mavenCentral()
        google()
        maven(url = "https://plugins.gradle.org/m2/")
    }
    dependencies {
        classpath(libs.gradle.agp)
        classpath(libs.gradle.kotlin)
        classpath(libs.gradle.serialization)
        classpath(libs.gradle.kotlinter)
    }
}

allprojects {
    repositories {
        mavenCentral()
        google()
        maven(url = "https://jitpack.io")
    }
    configurations.all {
        resolutionStrategy {
            // extensions-lib pulls injekt-core 65b0440, whose JitPack build is
            // broken (404). d649d37 is the same commit lineage and resolves.
            force("com.github.inorichi.injekt:injekt-core:d649d37")
        }
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory.asFile.get())
}
