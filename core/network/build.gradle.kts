import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.litebox.core.network"
    compileSdk = 36

    defaultConfig {
        minSdk = 32
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.all {
            val assetsDir = rootProject.file("app/src/main/assets")
            it.inputs.dir(assetsDir).withPathSensitivity(PathSensitivity.RELATIVE)
            it.systemProperty("jna.library.path", rootProject.file("rust/target/debug").absolutePath)
            it.systemProperty("litebox.assetsDir", assetsDir.absolutePath)
        }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(":core:rustbridge:buildRustHostForBindgen")
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:rustbridge"))
    implementation(libs.okhttp)
    implementation(libs.okio)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.jna.jvm) {
        artifact { type = "jar" }
    }
}
