import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.litebox.feature.shortcuts"
    compileSdk = 36

    defaultConfig {
        minSdk = 32
    }

    buildFeatures {
        compose = true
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
            val pslAssetFile = rootProject.file("app/src/main/assets/public_suffix_list.dat")
            val assetsDir = rootProject.file("app/src/main/assets")
            it.inputs.file(pslAssetFile).withPathSensitivity(PathSensitivity.NONE)
            it.inputs.dir(assetsDir).withPathSensitivity(PathSensitivity.RELATIVE)
            it.systemProperty("jna.library.path", rootProject.file("rust/target/debug").absolutePath)
            it.systemProperty("litebox.pslAssetPath", pslAssetFile.absolutePath)
            it.systemProperty("litebox.assetsDir", assetsDir.absolutePath)
        }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(":core:rustbridge:buildRustHostForBindgen")
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:database"))
    implementation(project(":core:rustbridge"))
    implementation(project(":core:ui"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidsvg)
    implementation(libs.coil3.compose)
    implementation(libs.coil3.network.okhttp)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.jna.jvm) {
        artifact { type = "jar" }
    }
}
