import java.util.Properties
import tasks.ReportGenerateTask
import tasks.DexPluginTask

plugins {
    `java-library`
    `maven-publish`
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

group = "org.usagi"
version = "1.0.0"

tasks.test {
    useJUnitPlatform()
}

ksp {
    arg("summaryOutputDir", "${projectDir}/.github")
}

tasks.jar {
    archiveFileName.set("raw.jar")
    exclude("android/**")
    exclude("androidx/annotation/**")
    exclude("androidx/preference/**")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-Xannotation-default-target=param-property",
            "-opt-in=kotlin.RequiresOptIn",
            "-opt-in=kotlin.contracts.ExperimentalContracts",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=tsuki.InternalParsersApi",
        )
    }
}

kotlin {
    jvmToolchain(11)
    sourceSets["main"].kotlin.srcDirs("build/generated/ksp/main/kotlin")
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}

// Keep the SDK's org.json and other bundled JVM packages off the compile classpath.
val webViewApi = tasks.register<Jar>("webViewApi") {
    archiveFileName.set("webview-compile-only.jar")
    destinationDirectory.set(layout.buildDirectory.dir("sdk-stubs"))
    val sdk = Properties().apply {
        val local = rootProject.file("local.properties")
        if (local.isFile) local.inputStream().use { load(it) }
    }.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME")
        ?: error("Set sdk.dir or ANDROID_HOME to the Android SDK used by dexJar")
    val platform = file(sdk).resolve("platforms").listFiles()
        ?.filter { it.resolve("android.jar").isFile }
        ?.maxByOrNull { it.name } ?: error("No Android SDK platform installed")
    from(zipTree(platform.resolve("android.jar"))) { include("android/**") }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.okhttp)
    implementation(libs.okio)
    implementation(libs.json)
    implementation(libs.androidx.collection)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.json.okio)
    implementation(libs.kotlinx.serialization.protobuf)

    api(libs.tsuki)
    api(libs.jsoup)

    compileOnly(files(webViewApi))

    ksp(project(":plugins-ksp"))

    testImplementation(libs.junit.api)
    testImplementation(libs.junit.engine)
    testImplementation(libs.junit.params)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.register("buildJar") {
    description = "Build all sources to a JAR file"
    dependsOn("test", "dexJar")
}

tasks.register<DexPluginTask>("dexJar") {
    description = "Dex classes after build"
    dependsOn(tasks.jar)
    inputJar.set(tasks.jar.flatMap { it.archiveFile })
    outputJar.set(layout.projectDirectory.file("build/libs/uma.jar"))
    classpath.from(configurations.runtimeClasspath)
}

tasks.register<ReportGenerateTask>("generateTestsReport") {
    description = "Generate a HTML file to get tests report"
}
