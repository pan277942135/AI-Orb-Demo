import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import com.aistudio.gradle.PrepareTab2PerimeterAssetsTask
import com.aistudio.gradle.PrepareWaterWorldAssetsTask

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.aiorbdemo.vxkrmq"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
    buildConfigField("String", "BUILD_REVISION", "\"${System.getenv("GITHUB_SHA") ?: "LOCAL"}\"")
    // Production keeps the 90 s T0 prewarm deadline. Software-GLES CI sessions (swangle on a
    // hosted runner) can need over 10 minutes to rasterise the 82 source masks, so the budget is
    // a build input instead of a hard-coded constant. See ORB_GLYPH_PREWARM_TIMEOUT_MS usage in
    // OrbGlyphTransitionRenderer.
    buildConfigField(
      "long",
      "ORB_GLYPH_PREWARM_TIMEOUT_MS",
      "${providers.gradleProperty("orbGlyphPrewarmTimeoutMs").getOrElse("90000")}L",
    )

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  sourceSets.getByName("main").assets.setSrcDirs(listOf(
    layout.buildDirectory.dir("generated/orbRuntimeAssets").get().asFile,
    layout.buildDirectory.dir("generated/waterWorldAssets").get().asFile,
    layout.buildDirectory.dir("generated/tab2PerimeterAssets").get().asFile,
  ))
}

// Keep the frozen six-frame storyboard in source control while excluding it from APK runtime assets.
val prepareOrbGlyphAssets = tasks.register<Sync>("prepareOrbGlyphAssets") {
  from("src/main/assets") {
    exclude("Water World：鲫鱼凝字六帧分镜.png")
  }
  into(layout.buildDirectory.dir("generated/orbRuntimeAssets"))
}

// Assemble verified Water World V2.1 runtime assets from the checked-in release source closure.
// Master PNG artwork is strictly excluded; every texture SHA-256 and mesh reference is validated.
val prepareWaterWorldAssets = tasks.register<PrepareWaterWorldAssetsTask>("prepareWaterWorldAssets") {
  reusedAssetsDir.set(
    rootProject.layout.projectDirectory.dir(
      "releases/water-world-v2-v21/tab3_transition_p0_01_v1_3/03_SOURCE_ASSETS/source_closure/WATER_WORLD_V2_1/01_REUSED_ASSETS"
    )
  )
  sceneManifestDir.set(
    rootProject.layout.projectDirectory.dir(
      "releases/water-world-v2-v21/tab3_transition_p0_01_v1_3/02_SCENE_MANIFEST"
    )
  )
  // Keep the accepted full V16 fish meshes in the staged output. The parallel raw
  // source-closure geometry directory only contains reduced UV meshes and would trigger
  // buildFishMesh()'s lower-detail fallback for all four fish.
  existingGeometryDir.set(
    rootProject.layout.projectDirectory.dir(
      "releases/water-world-v2-v21/tab3_transition_p0_01_v1_3/03_SOURCE_ASSETS/source_closure/main_checkout/WATER_WORLD_V2_1/02_SUPPLEMENTED_ASSETS/geometry"
    )
  )
  fishGeometryFile.set(
    rootProject.layout.projectDirectory.file(
      "releases/water-world-v2-v21/delivery/master_fish_geometry.json"
    )
  )
  ecologyGeometryFile.set(
    rootProject.layout.projectDirectory.file(
      "releases/water-world-v2-v21/delivery/master_ecology_geometry.json"
    )
  )
  residentLockFile.set(
    rootProject.layout.projectDirectory.file(
      "releases/water-world-v2-v21/five_resident_filaments_v1/01_PRE_IMPLEMENTATION/five_resident_geometry_lock.json"
    )
  )
  outputDirectory.set(layout.buildDirectory.dir("generated/waterWorldAssets/water_world_v2_1"))
}

// Package only the production V2 perimeter textures and their small runtime descriptors.
// The ZIP remains the immutable source of truth; the master, CPU previews and duplicate
// reference images are deliberately excluded from the APK.
val tab2PerimeterArchive = rootProject.file("docs/tab2/assets/TAB2_PERIMETER_HIFI_REFERENCE_ASSETS_V2.zip")
val tab2PerimeterMaster = rootProject.file("docs/tab2/assets/TAB2_P0_HIGH_FIDELITY_MASTER_V1.png")
val tab2PerimeterOutput = layout.buildDirectory.dir("generated/tab2PerimeterAssets")
val tab2PerimeterInputFiles = listOf(
  "textures/L1_RGBA.png",
  "textures/L1_NORMAL_RGB.png",
  "textures/L1_FLOW_RG.png",
  "textures/L2_RGBA.png",
  "textures/L2_NORMAL_RGB.png",
  "textures/L2_FLOW_RG.png",
  "textures/L3_RGBA.png",
  "textures/L3_NORMAL_RGB.png",
  "textures/L3_FLOW_RG.png",
  "textures/L4_DROPLET_ATLAS_RGBA.png",
  "geometry/CLOSED_ARC_LENGTH_LUT.json",
  "motion/KF01_KF06.json",
)
val prepareTab2PerimeterAssets = tasks.register<PrepareTab2PerimeterAssetsTask>("prepareTab2PerimeterAssets") {
  archiveFile.set(tab2PerimeterArchive)
  masterFile.set(tab2PerimeterMaster)
  outputDirectory.set(tab2PerimeterOutput)
  assetPaths.set(tab2PerimeterInputFiles)
  expectedArchiveSha256.set("f724393fa8254b9d18543747ec356ded8a6e91dd61311d72a9a5028d174b0004")
  expectedMasterSha256.set("a37819bba6b144ca7fec27ace55e5b319c41e67b89a11e70d51200bce8749d67")
}

tasks.matching {
  (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
    it.name.contains("lint", ignoreCase = true) ||
    it.name == "preBuild" ||
    it.name.startsWith("test")
}.configureEach { dependsOn(prepareWaterWorldAssets) }
tasks.matching {
  (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
    it.name.contains("lint", ignoreCase = true) ||
    it.name == "preBuild" ||
    it.name.startsWith("test")
}.configureEach { dependsOn(prepareTab2PerimeterAssets) }
tasks.matching {
  (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
    it.name.contains("lint", ignoreCase = true) ||
    it.name == "preBuild" ||
    it.name.startsWith("test")
}.configureEach { dependsOn(prepareOrbGlyphAssets) }

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  // implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  // implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.exifinterface)
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  // implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  androidTestImplementation(libs.androidx.uiautomator)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  // debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
