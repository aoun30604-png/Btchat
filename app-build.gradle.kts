plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// App icon files are generated here so no extra files need uploading
val resRoot = file("src/main/res")
fun writeRes(path: String, text: String) {
    val f = File(resRoot, path)
    f.parentFile.mkdirs()
    f.writeText(text.trimIndent())
}
writeRes("drawable/ic_launcher_fg.xml", """
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="48" android:viewportHeight="48">
    <group android:translateX="12" android:translateY="12">
        <path android:fillColor="#FFFFFF"
            android:pathData="M17.71,7.71L12,2h-1v7.59L6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 11,14.41V22h1l5.71,-5.71 -4.3,-4.29 4.3,-4.29zM13,5.83l1.88,1.88L13,9.59V5.83zM14.88,16.29L13,18.17v-3.76l1.88,1.88z"/>
    </group>
</vector>
""")
writeRes("drawable/ic_launcher_bg.xml", """
<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
    <solid android:color="#0F766E"/>
</shape>
""")
writeRes("mipmap-anydpi-v26/ic_launcher.xml", """
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_bg"/>
    <foreground android:drawable="@drawable/ic_launcher_fg"/>
</adaptive-icon>
""")
writeRes("mipmap-anydpi/ic_launcher.xml", """
<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item android:drawable="@drawable/ic_launcher_bg"/>
    <item android:drawable="@drawable/ic_launcher_fg"/>
</layer-list>
""")

writeRes("drawable/ic_notif.xml", """
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="#FFFFFF"
        android:pathData="M17.71,7.71L12,2h-1v7.59L6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 11,14.41V22h1l5.71,-5.71 -4.3,-4.29 4.3,-4.29zM13,5.83l1.88,1.88L13,9.59V5.83zM14.88,16.29L13,18.17v-3.76l1.88,1.88z"/>
</vector>
""")

android {
    namespace = "com.aoun.btchat"
    compileSdk = 34

    // Same signing key for every build, so a new APK installs over the old app
    signingConfigs {
        getByName("debug") {
            val ks = rootProject.file("debug.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    defaultConfig {
        applicationId = "com.aoun.btchat"
        minSdk = 24
        targetSdk = 34
        versionCode = 39
        versionName = "6.6"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    if (project.findProperty("onnx") == "true") {
        implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
    }
    if (project.findProperty("imagegen") == "true") {
        implementation("com.google.mediapipe:tasks-vision-image-generator:0.10.21")
    }
}
