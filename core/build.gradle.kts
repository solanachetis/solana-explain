import org.jetbrains.kotlin.gradle.dsl.ExplicitApiMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("org.jetbrains.kotlin.jvm")
    `maven-publish`
}

description = "Explains a Solana transaction in plain words from its bytes alone."

// The parsers under src/main/kotlin/**/generated are written by codama-kotlin at commit c2a539c. Do not edit them.
// To reproduce them: check out that commit of https://github.com/Solanachetis/codama-kotlin, run `npm ci` and
// `npm run build`, then run these two commands in its folder (<out> = this module's src/main/kotlin):
//   node dist/cli.js generate idl/token.json --out <out> --package io.github.solanachetis.explain.generated.token --runtime-package io.github.solanachetis.explain.generated.runtime
//   node dist/cli.js generate idl/squads.json --out <out> --package io.github.solanachetis.explain.generated.squads --runtime-package io.github.solanachetis.explain.generated.runtime --no-emit-runtime

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
        // This module is where the internal API lives; other modules have to opt in themselves.
        optIn.add("io.github.solanachetis.explain.InternalExplainApi")
    }
}

// Generated files declare no visibility, which explicit API mode rejects, and it cannot be turned off per file.
// So there is no module-wide `explicitApi()`: `main` (what ships) compiles without it, and a second compilation
// applies strict mode to everything but the generated files. That one ships nothing; it only fails the build.
val handWritten = kotlin.target.compilations.create("explicitApiCheck") {
    associateWith(kotlin.target.compilations.getByName("main"))
    defaultSourceSet.kotlin.srcDir("src/main/kotlin")
    defaultSourceSet.kotlin.exclude("**/generated/**")
}

tasks.named<KotlinCompile>("compileKotlin") {
    finalizedBy(handWritten.compileTaskProvider)
}

tasks.named<KotlinCompile>(handWritten.compileKotlinTaskName) {
    explicitApiMode.set(ExplicitApiMode.Strict)
}

tasks.check {
    dependsOn(handWritten.compileTaskProvider)
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencies {
    api("com.solanamobile:web3-solana:0.3.1")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}

tasks.test {
    useJUnitPlatform()
}

java {
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("release") {
            from(components["java"])
        }
    }
}
