package com.example.agent

/**
 * Generates the minimal Android WebViewAssetLoader wrapper project template
 * committed to the separate games repository (e.g. `jarvis-games`).
 * Loads game files completely offline from `assets/game/index.html` through WebViewAssetLoader.
 */
object GameApkTemplate {
    const val WORKFLOW_PATH = ".github/workflows/build-game-apk.yml"
    const val WORKFLOW_FILE_NAME = "build-game-apk.yml"

    fun buildTemplateFiles(
        appName: String,
        packageId: String,
        releaseTag: String
    ): Map<String, String> {
        val xmlSafeName = escapeXml(appName)
        return linkedMapOf(
            "settings.gradle.kts" to settingsGradle(appName),
            "build.gradle.kts" to rootBuildGradle(),
            "gradle.properties" to gradleProperties(),
            "app/build.gradle.kts" to appBuildGradle(packageId),
            "app/src/main/AndroidManifest.xml" to manifestXml(),
            "app/src/main/res/values/strings.xml" to stringsXml(xmlSafeName),
            "app/src/main/java/com/jarvisgames/player/MainActivity.kt" to mainActivityKt(),
            "game-meta.properties" to "releaseTag=$releaseTag\npackageId=$packageId\nappName=$appName\n",
            WORKFLOW_PATH to workflowYaml(releaseTag)
        )
    }

    private fun escapeXml(input: String): String = input
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "\\'")

    private fun settingsGradle(appName: String): String {
        val safeRoot = appName.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifBlank { "JarvisGame" }
        return """
            pluginManagement {
                repositories {
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    google()
                    mavenCentral()
                }
            }
            rootProject.name = "$safeRoot"
            include(":app")
        """.trimIndent()
    }

    private fun rootBuildGradle(): String = """
        plugins {
            id("com.android.application") version "8.7.2" apply false
            id("org.jetbrains.kotlin.android") version "2.0.21" apply false
        }
    """.trimIndent()

    private fun gradleProperties(): String = """
        org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
        android.useAndroidX=true
        kotlin.code.style=official
        android.nonTransitiveRClass=true
    """.trimIndent()

    private fun appBuildGradle(packageId: String): String = """
        plugins {
            id("com.android.application")
            id("org.jetbrains.kotlin.android")
        }

        android {
            namespace = "com.jarvisgames.player"
            compileSdk = 35

            defaultConfig {
                applicationId = "$packageId"
                minSdk = 24
                targetSdk = 35
                versionCode = 1
                versionName = "1.0"
            }

            buildTypes {
                debug {
                    isMinifyEnabled = false
                }
                release {
                    isMinifyEnabled = false
                }
            }

            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }

            kotlinOptions {
                jvmTarget = "17"
            }
        }

        dependencies {
            implementation("androidx.appcompat:appcompat:1.7.0")
            implementation("androidx.webkit:webkit:1.12.1")
        }
    """.trimIndent()

    private fun manifestXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <uses-permission android:name="android.permission.INTERNET" />

            <application
                android:allowBackup="true"
                android:label="@string/app_name"
                android:supportsRtl="true"
                android:hardwareAccelerated="true"
                android:usesCleartextTraffic="false"
                android:theme="@style/Theme.AppCompat.NoActionBar">
                <activity
                    android:name=".MainActivity"
                    android:exported="true"
                    android:configChanges="orientation|screenSize|keyboardHidden">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
    """.trimIndent()

    private fun stringsXml(xmlSafeName: String): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <string name="app_name">$xmlSafeName</string>
        </resources>
    """.trimIndent()

    private fun mainActivityKt(): String = """
        package com.jarvisgames.player

        import android.annotation.SuppressLint
        import android.os.Bundle
        import android.view.View
        import android.webkit.WebResourceRequest
        import android.webkit.WebResourceResponse
        import android.webkit.WebSettings
        import android.webkit.WebView
        import android.webkit.WebViewClient
        import androidx.appcompat.app.AppCompatActivity
        import androidx.webkit.WebViewAssetLoader

        class MainActivity : AppCompatActivity() {
            private lateinit var webView: WebView

            @SuppressLint("SetJavaScriptEnabled")
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    )

                val assetLoader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
                    .build()

                webView = WebView(this).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest
                        ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
                    }
                    loadUrl("https://appassets.androidplatform.net/assets/game/index.html")
                }
                setContentView(webView)
            }

            override fun onPause() {
                super.onPause()
                webView.onPause()
            }

            override fun onResume() {
                super.onResume()
                webView.onResume()
            }

            override fun onDestroy() {
                webView.destroy()
                super.onDestroy()
            }
        }
    """.trimIndent()

    private fun workflowYaml(releaseTag: String): String = """
        name: Build Game APK

        on:
          workflow_dispatch:
          push:
            branches: [ main, master ]

        permissions:
          contents: write

        jobs:
          build-apk:
            runs-on: ubuntu-latest
            steps:
              - name: Checkout
                uses: actions/checkout@v4

              - name: Set up JDK 17
                uses: actions/setup-java@v4
                with:
                  distribution: temurin
                  java-version: '17'

              - name: Set up Gradle
                uses: gradle/actions/setup-gradle@v4
                with:
                  gradle-version: '8.9'

              - name: Build Debug APK
                run: gradle assembleDebug --no-daemon

              - name: Check APK size against GitHub 2GB Release limit
                id: check_size
                run: |
                  APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
                  SIZE_BYTES=$(stat -c%s "${'$'}APK_PATH")
                  echo "apk_size=${'$'}SIZE_BYTES" >> "${'$'}GITHUB_OUTPUT"
                  if [ "${'$'}SIZE_BYTES" -ge 2147483648 ]; then
                    echo "APK exceeds GitHub 2GB release limit (${'$'}SIZE_BYTES bytes)." >&2
                    exit 1
                  fi

              - name: Read release tag
                id: meta
                run: |
                  TAG=$(grep '^releaseTag=' game-meta.properties | cut -d'=' -f2 | tr -d '\r')
                  if [ -z "${'$'}TAG" ]; then TAG="$releaseTag"; fi
                  echo "tag=${'$'}TAG" >> "${'$'}GITHUB_OUTPUT"

              - name: Publish APK to GitHub Release
                uses: softprops/action-gh-release@v2
                with:
                  tag_name: ${'$'}{{ steps.meta.outputs.tag }}
                  name: Game APK (${'$'}{{ steps.meta.outputs.tag }})
                  files: app/build/outputs/apk/debug/app-debug.apk
                  fail_on_unmatched_files: true
    """.trimIndent()
}
