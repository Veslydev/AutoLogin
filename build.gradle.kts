import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile

plugins { java }

group = "dev.vesly.autologin"
version = providers.gradleProperty("plugin_version").get()
val mc = providers.gradleProperty("mc").getOrElse("26.3.0")
val zenith = mapOf("26.3.0" to "3.8.2", "1.21.11" to "3.4.7").getValue(mc)
val runtimeJar = providers.gradleProperty("zenithRuntimeJar")
val fixedProtocolImage = providers.gradleProperty("nativeFixedProtocol").map(String::toBoolean).getOrElse(false)
val nativeBinary = layout.buildDirectory.file("native/AutoLogin-${project.version}+$mc${if (fixedProtocolImage) "-fixed-protocol" else ""}")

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

val nativeFeatureDir = layout.buildDirectory.dir("native-feature")
val nativeFeatureSource = layout.projectDirectory.file("src/native/java/dev/vesly/autologin/nativeimage/LoopbackReflection.java")
val graalHome = providers.gradleProperty("graalVmHome")
val compileNativeFeature = tasks.register<Exec>("compileNativeFeature") {
    inputs.file(nativeFeatureSource)
    inputs.property("graalVmHome", graalHome.orElse(""))
    outputs.dir(nativeFeatureDir)
    doFirst {
        val dir = nativeFeatureDir.get().asFile
        dir.mkdirs()
        commandLine(file("${graalHome.get()}/bin/javac"), "--add-modules", "org.graalvm.nativeimage",
            "-d", dir, nativeFeatureSource.asFile)
    }
}

val nativeCompile = tasks.register<Exec>("nativeCompile") {
    group = "build"
    description = "Bundle AutoLogin into a pinned Zenith native executable (opt-in)."
    val builderHeap = providers.gradleProperty("nativeBuilderHeapGiB").getOrElse("4").toInt()
    val pluginJar = tasks.jar.flatMap { it.archiveFile }
    dependsOn(tasks.jar)
    inputs.file(pluginJar)
    inputs.property("graalVmHome", graalHome.orElse(""))
    inputs.property("builderHeapGiB", builderHeap)
    inputs.files(runtimeJar.map { file(it) })
    outputs.file(nativeBinary)
    if (fixedProtocolImage) {
        dependsOn(compileNativeFeature)
        inputs.dir(nativeFeatureDir)
    }
    doFirst {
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
        val checksum = mapOf(
            "26.3.0" to "f18eca7ee9f7fc3dc606f6126cd30a01c077dcd1624b77a25a21d8194e21e20d",
            "1.21.11" to "e3ea582a0af9fbe01eb8c7e468f8be7edc7b1a8d2e409c3d545381b04dc46682",
        ).getValue(mc)
        check(HexFormat.of().formatHex(digest.digest()) == checksum) {
            "Native builds require the checksum-pinned official Zenith $zenith+java.$mc release JAR"
        }
        val out = nativeBinary.get().asFile
        out.parentFile.mkdirs()
        val args = mutableListOf("--no-fallback", "-Ob", "--parallelism=2", "-J-XX:ActiveProcessorCount=2",
            "-J-XX:+ExitOnOutOfMemoryError", "-J-Xmx${builderHeap}g", "--gc=serial", "-march=compatibility", "-R:MaxHeapSize=512m")
        val classpath = mutableListOf(core.path, pluginJar.get().asFile.path)
        if (fixedProtocolImage) {
            // Keep all of the release metadata except the eager ViaVersion reflection scan.
            val upstream = "META-INF/native-image/com.zenith/zenithproxy/native-image.properties"
            val original = ZipFile(core).use { zip -> zip.getInputStream(zip.getEntry(upstream)).bufferedReader().use { it.readText() } }
            val feature = Regex("--features=[^\\s]+")
            check(feature.findAll(original).count() == 1) { "Unexpected native reflection configuration in pinned Zenith JAR" }
            val featureDir = nativeFeatureDir.get().asFile
            val configDir = layout.buildDirectory.dir("native-feature-config").get().asFile
            val config = configDir.resolve("META-INF/native-image/dev.vesly/fixed-protocol/native-image.properties")
            config.parentFile.mkdirs()
            config.writeText(original.replace(feature, "--features=dev.vesly.autologin.nativeimage.LoopbackReflection"))
            classpath.add(featureDir.path)
            classpath.add(configDir.path)
            args += listOf("--exclude-config", ".*${Regex.escape(core.name)}", Regex.escape(upstream), "-J-Dautologin.native.core=${core.path}")
        }
        commandLine(listOf(nativeImage.path) + args + listOf("-cp", classpath.joinToString(File.pathSeparator), "-o", out.absolutePath, "com.zenith.Proxy"))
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
    providers.gradleProperty("paperEmailOnly").orNull?.let { systemProperty("autologin.paperEmailOnly", it) }
    if (providers.gradleProperty("testNative").isPresent) {
        dependsOn(nativeCompile)
        inputs.file(nativeBinary)
        systemProperty("autologin.nativeBinary", nativeBinary.get().asFile.absolutePath)
    }
}
