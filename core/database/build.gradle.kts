plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.sqldelight)
}

android {
    namespace = "com.litebox.core.database"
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
}

sqldelight {
    databases {
        create("LiteBoxDatabase") {
            packageName.set("com.litebox.core.database.litebox")
            srcDirs.setFrom("src/main/sqldelight/litebox")
        }
        create("PrefsDatabase") {
            packageName.set("com.litebox.core.database.prefs")
            srcDirs.setFrom("src/main/sqldelight/prefs")
        }
        create("ContentBlockerDatabase") {
            packageName.set("com.litebox.core.database.blocker")
            srcDirs.setFrom("src/main/sqldelight/blocker")
        }
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(libs.sqldelight.android.driver)
    implementation(libs.sqldelight.coroutines)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.sqldelight.sqlite.driver)
    testImplementation(libs.kotlinx.coroutines.test)
}
