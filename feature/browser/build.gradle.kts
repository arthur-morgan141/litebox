import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.litebox.feature.browser"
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
    implementation(project(":core:ui"))
    implementation(project(":core:database"))
    implementation(project(":core:prefs"))
    implementation(project(":core:network"))
    implementation(project(":core:rustbridge"))
    implementation(project(":core:webview"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.drawerlayout)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.coil3.compose)
    implementation(libs.coil3.network.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqldelight.sqlite.driver)
    testRuntimeOnly(libs.jna.jvm) {
        artifact { type = "jar" }
    }
}
