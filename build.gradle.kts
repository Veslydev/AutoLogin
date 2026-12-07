plugins { java }

group = "dev.vesly.autologin"
version = providers.gradleProperty("plugin_version").get()
val mc = providers.gradleProperty("mc").getOrElse("26.3.0")
val zenith = mapOf("26.3.0" to "3.8.2", "1.21.11" to "3.4.7").getValue(mc)
val runtimeJar = providers.gradleProperty("zenithRuntimeJar")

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
}
