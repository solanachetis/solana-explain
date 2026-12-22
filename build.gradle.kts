plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
    id("com.android.library") version "8.12.0" apply false
    id("com.android.application") version "8.12.0" apply false
}

// JitPack builds from a tag (see jitpack.yml) and says under which coordinates it serves the result. Using them here
// keeps the dependencies between our own modules right.
val jitpack = System.getenv("JITPACK") == "true"
val publishedGroup = if (jitpack) {
    "${System.getenv("GROUP")}.${System.getenv("ARTIFACT")}"
} else {
    "io.github.solanachetis.explain"
}
val publishedVersion = if (jitpack) System.getenv("VERSION") else version.toString()

subprojects {
    group = publishedGroup
    version = publishedVersion

    // What the published .pom files say. Only the three library modules apply maven-publish.
    plugins.withId("maven-publish") {
        val module = name
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set("solana-explain $module")
                    description.set(provider { project.description })
                    url.set("https://github.com/Solanachetis/solana-explain")
                    licenses {
                        license {
                            name.set("MIT License")
                            url.set("https://opensource.org/license/mit")
                        }
                    }
                    scm { url.set("https://github.com/Solanachetis/solana-explain") }
                }
            }
        }
    }
}
