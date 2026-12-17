import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
dependencies { testImplementation(libs.junit4) }

val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val localPython = rootProject.file("Python/pythoncore-3.15-64/python.exe")
val python = providers.environmentVariable("VERSEBOX_PYTHON").orElse(when {
    !windows -> "python3"
    localPython.isFile -> localPython.absolutePath
    else -> "python"
})
val source = providers.environmentVariable("SKYWARD_SOURCE")
val offline = gradle.startParameter.isOffline
val sdk = providers.environmentVariable("ANDROID_HOME").orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
    .orElse(providers.provider {
        val properties = Properties()
        rootProject.file("local.properties").inputStream().use { properties.load(it) }
        properties.getProperty("sdk.dir")
    })

tasks.register<Exec>("prepareRecovery") {
    inputs.files("prepare.py", "skyward/Cargo.lock", "skyward/Cargo.toml", fileTree("skyward") { include("**/*.rs") })
    inputs.property("localSkyward", source.orElse(""))
    outputs.dir(layout.buildDirectory.dir("assets"))
    outputs.file("build/cargo/aarch64-linux-android/release/libversebox_recovery.so")
    doFirst {
        val arguments = mutableListOf(python.get(), "prepare.py", "--ndk", sdk.get() + "/ndk/29.0.14206865")
        source.orNull?.let { arguments.addAll(listOf("--source", it)) }
        if (offline) arguments.add("--offline")
        commandLine(arguments)
    }
}

val recoveryFixture = tasks.register<Exec>("recoveryFixture") {
    dependsOn("prepareRecovery")
    inputs.files("prepare.py", "build/assets/recovery/skyward.sha256")
    outputs.file("build/files.img")
    commandLine(python.get(), "prepare.py", "--offline", "--files-image", "build/files.img")
}

tasks.test {
    dependsOn(recoveryFixture)
    inputs.files("build/files.img", "build/assets/recovery/skyward.img")
    useJUnit()
}
