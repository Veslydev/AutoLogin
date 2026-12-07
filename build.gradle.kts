import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

plugins { java }

group = "dev.vesly.autologin"
version = providers.gradleProperty("plugin_version").get()
val mc = providers.gradleProperty("mc").getOrElse("26.3.0")
val zenith = mapOf("26.3.0" to "3.8.2", "1.21.11" to "3.4.7").getValue(mc)
val runtimeJar = providers.gradleProperty("zenithRuntimeJar")
val nativeBinary = layout.buildDirectory.file("native/AutoLogin-${project.version}+$mc")

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

repositories {
    mavenCentral()
    maven("https://maven.2b2t.vc/releases")
    maven("https://maven.2b2t.vc/remote")
}

dependencies {
    val api = if (runtimeJar.isPresent) files(runtimeJar.get()) else "com.zenith:ZenithProxy:$zenith+$mc"
    compileOnly(api)
    testImplementation(api)
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
}

tasks.processResources {
    inputs.properties(mapOf("version" to project.version.toString(), "mc" to mc))
    filesMatching("zenithproxy.plugin.json") { expand("version" to project.version, "mc" to mc) }
}

tasks.jar {
    archiveFileName.set("${project.name}-${project.version}+${mc}.jar")
    manifest { attributes("Main-Class" to "dev.vesly.autologin.SecretEditor") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val nativeCompile = tasks.register<Exec>("nativeCompile") {
    group = "build"
    description = "Bundle AutoLogin into the pinned Zenith 26.3.0 native executable (opt-in)."
    val graalHome = providers.gradleProperty("graalVmHome")
    val builderHeap = providers.gradleProperty("nativeBuilderHeapGiB").getOrElse("4").toInt()
    val pluginJar = tasks.jar.flatMap { it.archiveFile }
    dependsOn(tasks.jar)
    inputs.file(pluginJar)
    inputs.property("graalVmHome", graalHome.orElse(""))
    inputs.property("builderHeapGiB", builderHeap)
    inputs.files(runtimeJar.map { file(it) })
    outputs.file(nativeBinary)
    doFirst {
        check(mc == "26.3.0") { "Native builds target Zenith 3.8.2 / Minecraft 26.3.0 only" }
        check(graalHome.isPresent && runtimeJar.isPresent) { "Supply -PgraalVmHome and -PzenithRuntimeJar" }
        check(builderHeap > 0) { "Native builder heap must be a positive number of GiB" }
        val nativeImage = file("${graalHome.get()}/bin/native-image")
        val core = file(runtimeJar.get())
        val digest = MessageDigest.getInstance("SHA-256")
        core.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        check(HexFormat.of().formatHex(digest.digest()) == "f18eca7ee9f7fc3dc606f6126cd30a01c077dcd1624b77a25a21d8194e21e20d") {
            "Native builds require the checksum-pinned official Zenith 3.8.2+java.26.3.0 release JAR"
        }
        val out = nativeBinary.get().asFile
        out.parentFile.mkdirs()
        commandLine(nativeImage, "--no-fallback", "-Ob", "--parallelism=2", "-J-XX:ActiveProcessorCount=2",
            "-J-XX:+ExitOnOutOfMemoryError", "-J-Xmx${builderHeap}g", "--gc=serial",
            "-march=compatibility", "-R:MaxHeapSize=512m", "-cp",
            core.path + File.pathSeparator + pluginJar.get().asFile.path,
            "-o", out.absolutePath, "com.zenith.Proxy")
    }
}

tasks.test {
    useJUnitPlatform()
    val sandbox = layout.buildDirectory.dir("test-workdir")
    workingDir(sandbox)
    doFirst { sandbox.get().asFile.mkdirs() }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
    if (runtimeJar.isPresent) {
        val pluginJar = tasks.jar.flatMap { it.archiveFile }
        dependsOn(tasks.jar)
        inputs.files(runtimeJar, pluginJar)
        systemProperty("autologin.runtimeJar", file(runtimeJar.get()).absolutePath)
        systemProperty("autologin.pluginJar", pluginJar.get().asFile.absolutePath)
    }
    providers.gradleProperty("paperPort").orNull?.let { systemProperty("autologin.paperPort", it) }
    providers.gradleProperty("paperPhase").orNull?.let { systemProperty("autologin.paperPhase", it) }
    providers.gradleProperty("paperBackend").orNull?.let { systemProperty("autologin.paperBackend", it) }
    providers.gradleProperty("paperEmail").orNull?.let { systemProperty("autologin.paperEmail", it) }
    if (providers.gradleProperty("testNative").isPresent) {
        dependsOn(nativeCompile)
        inputs.file(nativeBinary)
        systemProperty("autologin.nativeBinary", nativeBinary.get().asFile.absolutePath)
    }
}
